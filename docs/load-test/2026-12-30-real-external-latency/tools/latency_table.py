"""운영 기록 분포표(#712)와 뽑기. 가짜 외부 API(fake_real.py), 가짜 영상 분석(fake_pipeline_real.py), M1(m1_check.py)이 같이 쓴다.

표준 라이브러리만. 맥·Windows·컨테이너(python 3.8 이상) 어디서나 돈다. 바깥으로 아무것도 보내지 않는다.

출처: 이슈 #712 본문의 집계(운영 api_call_logs 2026-09-04 ~ 12-28, 8,971건, 성공했고 다시 시도하지 않은 한 번 호출 시간 ms).
이 파일은 그 숫자만 옮겼다. 운영 DB에는 접속하지 않았다.

뽑는 방법: 분위수 점(p10 ~ 최대)을 잇는 조각별 직선 역누적분포. p0(가장 짧은 값)은 기록에 없어 p10과 p25를 이은 직선을
0까지 늘린 값으로 두고 p10의 절반 밑으로는 내리지 않는다(추정). 같은 종류 안의 값 순서는 씨앗으로 정해진다(Streams).
100번마다 층을 나눠 뽑아(_Kind) 짧은 구간에서도 분포와 실패 비율이 표와 맞게 한다.

실패 비율(한 번 시도가 실패할 확률) = (다시 시도한 횟수 + 끝내 실패) / (호출 + 다시 시도한 횟수).
이슈의 "호출 → 다시 시도한 횟수, 끝내 실패"를 호출 = 기록 줄 수(논리 호출), 다시 시도 = 그 줄들의 시도 수 합 - 줄 수로 읽은 값이다.
기록에 실패가 적히지 않은 호출은 0으로 둔다. place-embedding 실패 146건은 이슈대로 이틀 사고라 평소 비율로 쓰지 않는다.
"""
import hashlib
import random
import threading

QS = (0.10, 0.25, 0.50, 0.75, 0.90, 0.95, 0.98, 0.99, 1.00)

# 이름: (건수, p10, p25, p50, p75, p90, p95, p98, p99, 최대, 지난 시험의 고정값 ms 또는 None)
TABLE = {
    "gemini place-embedding-batch": (1733, 1057, 1147, 1336, 1414, 1489, 1655, 1749, 1875, 1875, 300),
    "gemini place-embedding": (513, 355, 367, 391, 467, 510, 560, 887, 928, 1068, 300),
    "gemini conversation-query-embedding": (54, 326, 338, 351, 370, 487, 498, 504, 523, 523, 300),
    "gemini extract_places.collect": (526, 2347, 2993, 4142, 6096, 9264, 12718, 18930, 39813, 90944, None),
    "gemini extract_places.filter": (473, 2104, 2802, 3892, 5156, 8688, 11336, 18725, 33141, 84684, None),
    "gemini trip-plan.draft": (334, 716, 934, 1419, 3794, 8816, 13315, 23007, 28400, 64696, 6000),
    "gemini select_place_match": (293, 713, 817, 1047, 1384, 5247, 7378, 10583, 27310, 40654, None),
    "gemini conversation-turn": (173, 594, 705, 873, 1064, 2490, 4096, 4742, 5601, 19160, 6000),
    "gemini recommendation-explanation": (152, 808, 874, 964, 1194, 5414, 8658, 10870, 14772, 15089, 6000),
    "gemini tag_places": (102, 771, 1292, 1991, 2290, 2610, 4892, 18081, 33617, 59401, 6000),
    "gemini verify_places": (91, 671, 740, 862, 1398, 4428, 8387, 14331, 35832, 35832, 6000),
    "gemini summarize_reviews": (83, 1350, 1598, 1912, 2739, 8032, 15929, 53565, 92732, 92732, 6000),
    "gemini generate_itinerary": (17, 854, 961, 1245, 1587, 13829, 23207, 23207, 23207, 23207, 6000),
    "gemini place-photo-pick": (14, 2102, 2204, 2572, 3017, 5565, 5809, 5809, 5809, 5809, 3000),
    "google nearby-search-alternative": (1087, 61, 72, 106, 167, 279, 379, 520, 739, 2011, 250),
    "google text-search-hours": (194, 164, 177, 198, 229, 272, 416, 524, 662, 914, 250),
    "google place-details": (96, 108, 125, 155, 238, 313, 414, 474, 479, 479, 250),
    "kakao keyword_search": (1750, 65, 78, 157, 309, 735, 1076, 1403, 2493, 8302, 175),
    "kakao keyword_search_near": (529, 66, 70, 75, 98, 166, 304, 399, 508, 1303, 175),
    "kakao address_search": (259, 68, 136, 254, 892, 1883, 2696, 3506, 3813, 4303, 175),
    "kakao image-search": (16, 62, 67, 85, 120, 203, 217, 217, 217, 217, 200),
}

# (호출, 다시 시도한 횟수, 끝내 실패). 이슈 #712 "재시도와 실패" 문단.
RETRY_RECORD = {
    "gemini trip-plan.draft": (383, 55, 11),
    "gemini extract_places.filter": (543, 103, 6),
    "gemini extract_places.collect": (575, 52, 9),
    "gemini summarize_reviews": (95, 19, 0),
    "gemini select_place_match": (304, 14, 0),
    "gemini recommendation-explanation": (169, 0, 17),
    "gemini conversation-turn": (176, 0, 3),
    "google nearby-search-alternative": (1088, 0, 1),
}

MIN_RECORDS = 50  # 이보다 적으면 추정으로 표시한다(과제 조건)

# 기록이 없는 호출: 지난 시험(2026-12-30-all-features README 4.3)의 고정값을 그대로 쓰고 추정으로 표시한다.
NO_RECORD_FIXED_MS = {
    "gemini trip-plan.parse-request": 6000,  # 운영 기록 표에 없음
    "expo push": 300,
    "web push": 200,
    "openweather": 200,
    "seoul citydata": 300,
    "image download": 150,
    "kakao login/telemetry": 100,
    "google photo media": 250,
}

# 영상 분석 한 번의 시간 = 나머지(내려받기·오디오·프레임 등, 기록 없음) + collect + filter (+ 실패 시 다시 시도와 기다림).
# 나머지는 운영 분석 중앙값 26초(AsyncConfig 주석, 지난 시험 4.3)에서 collect + filter 합의 중앙값을 뺀 고정값이다(추정).
ANALYSIS_TOTAL_MEDIAN_MS = 26000


def failure_rate(name):
    rec = RETRY_RECORD.get(name)
    if not rec:
        return 0.0
    calls, retries, final = rec
    return (retries + final) / float(calls + retries)


def estimated(name):
    """추정으로 표시할 호출인가. 기록 50건 미만이거나 기록이 없다."""
    row = TABLE.get(name)
    return row is None or row[0] < MIN_RECORDS


def points(name):
    """(누적 확률, ms) 점들. 첫 점은 p0 추정."""
    row = TABLE[name]
    vals = row[1:10]
    p10, p25 = vals[0], vals[1]
    slope = (p25 - p10) / (QS[1] - QS[0])
    p0 = max(p10 * 0.5, p10 - slope * QS[0])
    return [(0.0, p0)] + list(zip(QS, vals))


def inverse(name, u):
    pts = points(name)
    for (q0, v0), (q1, v1) in zip(pts, pts[1:]):
        if u <= q1:
            if q1 == q0:
                return v1
            return v0 + (v1 - v0) * (u - q0) / (q1 - q0)
    return pts[-1][1]


BLOCK = 100


class _Kind:
    """한 종류의 난수열. 100번을 한 묶음으로 층을 나눠 뽑는다.
    지연: 묶음 안 100칸([j/100, (j+1)/100))에서 하나씩, 칸 순서는 섞는다. 실패: 묶음마다 비율 x 100(누적 반올림)개를 섞인 자리에.
    그래서 100번마다 분포와 실패 비율이 거의 정확히 맞고, 순서는 씨앗으로 정해진 무작위다."""

    def __init__(self, seed, kind):
        self.kind = kind
        self.rng = random.Random(int(hashlib.sha256((str(seed) + ":" + kind).encode()).hexdigest()[:16], 16))
        self.rate = failure_rate(kind)
        self.block = -1
        self.queue = []

    def refill(self):
        self.block += 1
        r = self.rng
        cells = list(range(BLOCK))
        r.shuffle(cells)
        us = [(c + r.random()) / BLOCK for c in cells]
        k = int((self.block + 1) * self.rate * BLOCK + 1e-9) - int(self.block * self.rate * BLOCK + 1e-9)
        fails = [True] * k + [False] * (BLOCK - k)
        r.shuffle(fails)
        self.queue = [(u, fl, r.random(), r.random()) for u, fl in zip(us, fails)]

    def next(self):
        if not self.queue:
            self.refill()
        return self.queue.pop(0)


class Streams:
    """종류마다 따로 씨앗을 둔 난수열. 같은 씨앗이면 종류마다 같은 순서의 값이 나온다(요청이 오는 순서와 상관없이 n번째 값은 같다)."""

    def __init__(self, seed):
        self.seed = str(seed)
        self.lock = threading.Lock()
        self.kinds = {}

    def draw(self, kind):
        """(지연 ms, 기록 실패 여부, 덧씌운 실패 판정용 0~1 값, 덧씌운 실패의 종류 0~1 값)."""
        with self.lock:
            k = self.kinds.get(kind)
            if k is None:
                k = self.kinds[kind] = _Kind(self.seed, kind)
            u, fail, g, s = k.next()
        return (inverse(kind, u) if kind in TABLE else None), fail, g, s


def analysis_other_ms(samples=20000, seed=712):
    """나머지 고정값 = 26초 - (collect + filter) 합의 중앙값. 같은 씨앗으로 늘 같은 값."""
    r = random.Random(seed)
    sums = sorted(inverse("gemini extract_places.collect", r.random()) + inverse("gemini extract_places.filter", r.random())
                  for _ in range(samples))
    return max(0.0, ANALYSIS_TOTAL_MEDIAN_MS - sums[len(sums) // 2])


if __name__ == "__main__":
    print("호출 | 건수 | 추정 | 실패 비율 %")
    for k in TABLE:
        print("%s | %d | %s | %.1f" % (k, TABLE[k][0], "추정" if estimated(k) else "", 100 * failure_rate(k)))
    print("영상 분석 나머지 고정값 ms: %.0f" % analysis_other_ms())

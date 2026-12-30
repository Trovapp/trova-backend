"""가짜 영상 분석(#712). 지난 fake_pipeline.py(T88, 고치지 않음)처럼 메모리 110MiB를 잡고 PipelineOutput JSON 하나를 낸다.
다른 것은 걸리는 시간이다.

FAKE_PIPELINE_MODE=fixed: 지난 시험과 같은 25초(FAKE_PIPELINE_SECONDS).
FAKE_PIPELINE_MODE=real: 단계별 기록으로 만든 분포(추정). 한 번 분석 =
  나머지(내려받기·오디오·프레임 등, 기록 없음, latency_table.analysis_other_ms: 운영 중앙값 26초 - collect+filter 합의 중앙값)
  + collect 한 번(운영 extract_places.collect 분포) + filter 한 번(extract_places.filter 분포).
  각 시도는 기록된 실패 비율(collect 9.7%, filter 16.9%)로 503 실패하고, 실패하면 pipeline-test/extract_places.py와 같은 규칙으로
  다시 시도한다(최대 5번, 5·10·20·30초 기다림, 5xx 기다림 합 30초 상한). collect가 끝내 실패하면 분석 실패,
  filter가 끝내 실패하면 1차 후보로 진행한다(extract_places.py #625와 같음).
  한 번 시도의 상태와 지연은 가짜 외부 API의 GET /__draw(시험 망 안 주소)에서 받는다. 그래서 같은 씨앗 열·같은 덧씌우기
  (S2 느려짐, S3 실패)·같은 호출 통계를 쓴다. 가짜 서버에 닿지 못하면 이 분석의 씨앗으로 직접 뽑는다(그때는 덧씌우기도 /__overlay로 본다).
  단계마다 extract_places.py와 같은 TROVA_API_LOG: 줄을 stderr에 남겨 시험 DB api_call_logs에 시도 수가 쌓이게 한다.
씨앗: FAKE_SEED와 영상 주소로 정한다. 같은 주소는 같은 씨앗에서 늘 같은 시간이 나온다.
네트워크는 시험 망 안 가짜 서버의 제어 포트만 쓴다(읽기만). 바깥으로는 아무것도 보내지 않는다.
m1_check.py는 simulate()를 기다리지 않는 모드로 불러 분포만 센다.
"""
import hashlib
import json
import os
import random
import sys
import time
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import latency_table as lt  # noqa: E402

MAX_ATTEMPTS, BASE_DELAY, MAX_DELAY, MAX_UNAVAILABLE_WAIT = 5, 5.0, 30.0, 30.0  # pipeline-test/extract_places.py와 같은 값
CONTROL = os.environ.get("FAKE_CONTROL_URL", "http://198.51.100.10:8081")
OVERLAY_URL, DRAW_URL = CONTROL + "/__overlay", CONTROL + "/__draw"


class Run:
    def __init__(self, url, seed, dry=False, overlay=None):
        self.rng = random.Random(int(hashlib.sha256((str(seed) + ":pipeline:" + url).encode()).hexdigest()[:16], 16))
        self.dry, self.fixed_overlay, self.clock, self.steps = dry, overlay, 0.0, []

    def sleep(self, s):
        self.clock += s
        if not self.dry:
            time.sleep(s)

    def overlay(self):
        if self.fixed_overlay is not None:
            ov = self.fixed_overlay
        else:
            try:
                with urllib.request.urlopen(OVERLAY_URL, timeout=2) as r:
                    ov = json.loads(r.read()).get("overlay") or {}
            except (OSError, ValueError):
                ov = {}
        return (ov.get("slow") or {}).get("gemini", 1), (ov.get("fail") or {}).get("gemini", 0.0)

    def remote(self, kind):
        """가짜 서버의 /__draw에서 (상태, 지연 ms)를 받는다. 못 받으면 None(이 분석의 씨앗으로 직접 뽑는다)."""
        if self.dry or self.fixed_overlay is not None:
            return None
        try:
            q = urllib.parse.urlencode({"kind": kind})
            with urllib.request.urlopen(DRAW_URL + "?" + q, timeout=2) as r:
                d = json.loads(r.read())
            return int(d["status"]), float(d["ms"])
        except (OSError, ValueError, KeyError):
            return None

    def attempt(self, kind, attempt):
        got = self.remote(kind)
        if got is not None:
            status, ms = got
            self.sleep(ms / 1000.0)
            self.steps.append({"kind": kind, "attempt": attempt + 1, "status": status, "ms": round(ms), "from": "server"})
            return status
        slow, forced = self.overlay()
        ms, f, g, s = lt.inverse(kind, self.rng.random()), self.rng.random(), self.rng.random(), self.rng.random()
        status = 200
        if g < forced:
            status, ms = (429 if s < 0.5 else 500), 200
        else:
            ms *= slow
            if f < lt.failure_rate(kind):
                status = 503
        self.sleep(ms / 1000.0)
        self.steps.append({"kind": kind, "attempt": attempt + 1, "status": status, "ms": round(ms)})
        return status

    def step(self, kind):
        """한 단계를 다시 시도까지(extract_places.py 규칙). (성공, 시도 수)."""
        t0, waited, waited_5xx, attempts = self.clock, 0.0, 0.0, 0
        ok = False
        for attempt in range(MAX_ATTEMPTS):
            attempts = attempt + 1
            status = self.attempt(kind, attempt)
            if status == 200:
                ok = True
                break
            if attempt == MAX_ATTEMPTS - 1:
                break
            delay = min(MAX_DELAY, BASE_DELAY * (2 ** attempt))
            if status >= 500:
                room = MAX_UNAVAILABLE_WAIT - waited_5xx
                if room <= 0:
                    break
                delay = min(delay, room)
                waited_5xx += delay
            waited += delay
            self.sleep(delay)
        if not self.dry:
            entry = {"provider": "gemini", "operation": kind.split(" ", 1)[1], "latencyMs": round((self.clock - t0) * 1000),
                     "success": ok, "attempts": attempts, "waitedMs": round(waited * 1000)}
            if not ok:
                entry["errorMessage"] = "fake: failed after retries"
            print("TROVA_API_LOG:" + json.dumps(entry), file=sys.stderr, flush=True)
        return ok, attempts


def simulate(url, seed, mode="real", dry=False, overlay=None):
    """(성공, 걸린 초, 단계 기록)."""
    run = Run(url, seed, dry, overlay)
    if mode == "fixed":
        run.sleep(float(os.environ.get("FAKE_PIPELINE_SECONDS", "25")))
        return True, run.clock, run.steps
    run.sleep(lt.analysis_other_ms() / 1000.0)
    ok, _ = run.step("gemini extract_places.collect")
    if not ok:
        return False, run.clock, run.steps
    run.step("gemini extract_places.filter")  # 끝내 실패해도 1차 후보로 진행
    return True, run.clock, run.steps


def main():
    url = sys.argv[1] if len(sys.argv) > 1 else "unknown"
    mib = int(os.environ.get("FAKE_PIPELINE_MIB", "110"))
    mode = os.environ.get("FAKE_PIPELINE_MODE", "real")
    started = time.time()
    held = bytearray(mib * 1024 * 1024)  # 실제로 쓰는 메모리가 되도록 페이지마다 값을 쓴다
    for i in range(0, len(held), 4096):
        held[i] = 1
    ok, _, steps = simulate(url, os.environ.get("FAKE_SEED", "712"), mode)
    print("[fake_pipeline_real] " + json.dumps({"mode": mode, "steps": steps}), file=sys.stderr, flush=True)
    if not ok:
        raise SystemExit("Gemini API error: fake collect failed after retries")
    key = hashlib.sha1(url.encode()).hexdigest()[:8]
    places = [
        {"name": f"합성 장소 {key}-{n}", "region": "서울", "category": "관광지", "confidence": 0.95,
         "dayNumber": None, "orderInDay": None, "nameCandidates": [], "address": None, "videoNotes": []}
        for n in range(1, 5)
    ]
    # timings는 앱에서 Map<String, Long>이라 숫자만 넣는다.
    timings = {"fake": int((time.time() - started) * 1000), "fakeAttempts": len(steps),
               "fakeGeminiMs": int(sum(s["ms"] for s in steps))}
    print(json.dumps({"title": f"합성 영상 {key}", "places": places, "timings": timings,
                      "resources": {"maxRssKib": mib * 1024}}, ensure_ascii=False))
    del held


if __name__ == "__main__":
    main()

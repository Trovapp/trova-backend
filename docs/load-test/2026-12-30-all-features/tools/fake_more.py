"""모든 기능 부하 시험(#700)의 가짜 외부 API. T88 fake_external.py(읽기만)를 import해 늘린다(표준 라이브러리만).

T88 서버가 이미 하던 것: 카카오 키워드·주소·이미지 검색, 이미지 받기, Gemini 사진 고르기·임베딩, Google 장소(빈 응답).
여기서 더하거나 바꾸는 것:
- Gemini 글 생성: 프롬프트 모양을 보고 앱이 읽을 수 있는 JSON을 돌려준다(일정 초안·영상 일정·장소 고르기·태깅·리뷰 요약·검증·
  요청 문장 읽기). 대화는 도구가 선언돼 있고 도구 결과가 아직 없으면 도구 호출(대안 찾기·빈 시간 추천)을, 있으면 짧은 답을 준다.
  모양을 모르면 T88과 같은 사진 고르기 답을 준다(그 수는 gemini_unknown으로 따로 센다).
- Google 장소: 근처·글 검색은 요청 중심 근처의 합성 장소 10곳, 상세는 리뷰 3개와 전화, 영업시간 검색은 매일 09~21시.
  합성 장소 id는 40개만 돌려 써서 앱 DB의 장소 행이 끝없이 늘지 않게 한다.
- Expo 푸시, 웹 푸시(FCM·모질라·애플·WNS), OpenWeather 예보, 서울 혼잡도(평문 8088), 카카오 로그인 주소, PostHog,
  ship-and-ping: 같은 모양의 성공 응답.
- 호스트별 호출 수를 /__stats에 더한다. 모르는 호스트·경로는 unknown_host:<이름>으로 센다(0이어야 한다).
지연 기본값(ms)은 README "가짜 외부 API 지연" 표에 근거와 함께 적었다. 근거가 없는 것은 추정이라고 적었다.
바깥 인터넷으로는 아무 요청도 보내지 않는다. 키 값은 보지도 기록하지도 않는다.
"""
import json
import math
import os
import re
import ssl
import sys
import threading
import time
import urllib.parse
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.environ.get("T88_DIR", "/t88"))
import fake_external as base  # noqa: E402  T88 파일(고치지 않음)

DELAY = dict(base.DELAY)
DELAY.update({
    "gemini_text": int(os.environ.get("FAKE_GEMINI_TEXT_MS", "6000")),
    "expo": int(os.environ.get("FAKE_EXPO_MS", "300")),
    "webpush": int(os.environ.get("FAKE_WEBPUSH_MS", "200")),
    "weather": int(os.environ.get("FAKE_WEATHER_MS", "200")),
    "seoul": int(os.environ.get("FAKE_SEOUL_MS", "300")),
    "misc": int(os.environ.get("FAKE_MISC_MS", "100")),
})
count = base.count
POOL = 40


def gemini_text(text):
    return base.gemini_text_response(text)


def all_text(req):
    out = []
    for c in req.get("contents", []) or []:
        for p in c.get("parts", []) or []:
            if isinstance(p, dict) and isinstance(p.get("text"), str):
                out.append(p["text"])
    si = req.get("systemInstruction") or req.get("system_instruction") or {}
    for p in si.get("parts", []) or []:
        if isinstance(p, dict) and isinstance(p.get("text"), str):
            out.append(p["text"])
    return "\n".join(out)


def json_after(text, label):
    """'라벨: [..]' 또는 '라벨: {..}'의 JSON을 읽는다."""
    i = text.find(label)
    if i < 0:
        return None
    s = text[i + len(label):].lstrip()
    try:
        value, _ = json.JSONDecoder().raw_decode(s)
        return value
    except ValueError:
        return None


def gemini_generate(req):
    """(통계 이름, 응답 본문). 앱 쪽 검증을 통과하는 최소한의 값을 만든다."""
    text = all_text(req)
    contents = req.get("contents", []) or []
    tools = req.get("tools") or []
    # 대화(GeminiChatClientImpl): 도구가 선언돼 있다.
    if tools:
        names = [d.get("name") for t in tools for d in (t.get("functionDeclarations") or t.get("function_declarations") or [])]
        answered = any(isinstance(p, dict) and ("functionResponse" in p or "function_response" in p)
                       for c in contents for p in (c.get("parts") or []))
        if not answered:
            for name in ("find_alternatives", "get_gap_recommendations"):
                if name in names:
                    call = {"functionCall": {"name": name, "args": {}}}
                    return "gemini_chat_tool", {"candidates": [{"content": {"role": "model", "parts": [call]},
                                                                "finishReason": "STOP", "index": 0}],
                                                "usageMetadata": {"promptTokenCount": 900, "candidatesTokenCount": 20,
                                                                  "totalTokenCount": 920}}
        return "gemini_chat_text", gemini_text("합성 답변이에요. 위 후보 중에서 골라 보세요.")
    if "일정 초안을 짜는 도구" in text:
        m = re.search(r"(\d+)일짜리 일정 초안", text)
        days = max(1, int(m.group(1))) if m else 1
        ids = [int(x) for x in re.findall(r"^- id=(\d+) \|", text, flags=re.M)]
        plan = {d: [] for d in range(1, days + 1)}
        excluded = []
        for k, pid in enumerate(ids):
            d = k % days + 1
            if len(plan[d]) >= 7:
                excluded.append({"placeId": pid, "reason": "모든 날이 꽉 차서 이번 일정에서 뺐어요."})
                continue
            plan[d].append(pid)
        out = {"days": [], "excluded": excluded}
        for d, pids in plan.items():
            items = []
            for j, pid in enumerate(pids):
                start = 9 * 60 + j * 100
                items.append({"placeId": pid, "start": "%02d:%02d" % divmod(start, 60),
                              "end": "%02d:%02d" % divmod(start + 60, 60)})
            out["days"].append({"day": d, "items": items})
        return "gemini_draft", gemini_text(json.dumps(out, ensure_ascii=False))
    if "여행 일수와 시작 날짜를 읽어" in text:
        return "gemini_parse_request", gemini_text(json.dumps({"days": 2, "startDate": None}))
    places = json_after(text, "장소 목록:")
    if isinstance(places, list) and "dayNumber" in text:
        per_day = 4
        out = [{"id": p.get("id"), "dayNumber": k // per_day + 1, "orderInDay": k % per_day + 1}
               for k, p in enumerate(places) if isinstance(p, dict)]
        return "gemini_itinerary", gemini_text(json.dumps(out))
    cands = json_after(text, "선택 대상 목록:")
    if isinstance(cands, list):
        out = [{"index": c.get("index", k), "selectedCandidateIndex": 0 if c.get("candidates") else None}
               for k, c in enumerate(cands) if isinstance(c, dict)]
        return "gemini_select", gemini_text(json.dumps(out))
    cands = json_after(text, "태깅 대상 목록:")
    if isinstance(cands, list):
        out = [{"index": c.get("index", k), "mood": "CALM", "space": "MIXED"} for k, c in enumerate(cands) if isinstance(c, dict)]
        return "gemini_tag", gemini_text(json.dumps(out))
    cands = json_after(text, "검증 대상 목록:")
    if isinstance(cands, list):
        out = [{"index": c.get("index", k), "valid": True} for k, c in enumerate(cands) if isinstance(c, dict)]
        return "gemini_verify", gemini_text(json.dumps(out))
    if "리뷰 목록:" in text and "highlights" in text:
        out = {"highlights": "합성 요약 **조용한** 곳", "pros": ["넓다"], "cons": ["주차가 어렵다"], "hours": None,
               "fee": None, "tips": ["오전 방문"], "checklist": ["편한 신발"]}
        return "gemini_summary", gemini_text(json.dumps(out, ensure_ascii=False))
    count("gemini_unknown")
    return "gemini_generate", gemini_text(json.dumps({"picks": [0, 1, 2], "reasons": {"0": "외관", "1": "실내", "2": "대표 풍경"}},
                                                    ensure_ascii=False))


def center_of(req):
    for key in ("locationRestriction", "locationBias"):
        c = ((req.get(key) or {}).get("circle") or {}).get("center") or {}
        if "latitude" in c:
            return float(c["latitude"]), float(c["longitude"])
    return 37.5665, 126.9780


def google_places(center, n=10):
    lat, lng = center
    out = []
    for k in range(n):
        g = (int(abs(lat * 1000) + abs(lng * 1000)) + k) % POOL
        ang = 2 * math.pi * k / n
        out.append({"id": "t700-g-%d" % g, "displayName": {"text": "합성 구글 장소 %d" % g, "languageCode": "ko"},
                    "types": ["cafe" if k % 2 else "tourist_attraction"], "rating": 4.0 + (k % 9) / 10,
                    "userRatingCount": 50 + k * 7, "priceLevel": "PRICE_LEVEL_MODERATE",
                    "location": {"latitude": lat + 0.004 * math.sin(ang), "longitude": lng + 0.004 * math.cos(ang)},
                    "formattedAddress": "서울 합성구 합성로 %d" % g,
                    "regularOpeningHours": {"periods": [{"open": {"day": d, "hour": 9, "minute": 0},
                                                         "close": {"day": d, "hour": 21, "minute": 0}} for d in range(7)]}})
    return out


def weather_forecast():
    now = int(time.time()) // 10800 * 10800
    return {"cod": "200", "list": [{"dt": now + k * 10800, "dt_txt": time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(now + k * 10800)),
                                    "pop": 0.1} for k in range(40)]}


PUSH_HOSTS = ("fcm.googleapis.com", "updates.push.services.mozilla.com")


def read_body(h):
    """Content-Length와 chunked 둘 다 읽는다. 앱의 큰 요청(임베딩 묶음 100개)은 chunked로 와서 T88 읽기로는 빈 본문이 됐다."""
    if "chunked" in (h.headers.get("Transfer-Encoding") or "").lower():
        out = b""
        while True:
            size = int(h.rfile.readline().split(b";")[0].strip() or b"0", 16)
            if size == 0:
                while h.rfile.readline() not in (b"\r\n", b"\n", b""):
                    pass
                return out
            out += h.rfile.read(size)
            h.rfile.readline()
    return base.Fake.body(h)


class More(base.Fake):
    def route(self, method):
        host = (self.headers.get("Host") or "").split(":")[0].lower()
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        raw = read_body(self) if method in ("POST", "PUT", "PATCH", "DELETE") else b""
        self.body = lambda: raw  # T88 route가 다시 읽지 않게
        if self.server.server_port == 8081:
            return self.control(path)
        if host == "generativelanguage.googleapis.com" and (":generateContent" in path or ":streamGenerateContent" in path):
            try:
                req = json.loads(raw or b"{}")
            except ValueError:
                req = {}
            name, body = gemini_generate(req)
            count(name)
            return self.send_json(200, body, DELAY["gemini_text"])
        if host == "places.googleapis.com":
            try:
                req = json.loads(raw or b"{}")
            except ValueError:
                req = {}
            if path in ("/v1/places:searchNearby", "/v1/places:searchText"):
                count("google_" + path.split(":")[1])
                places = google_places(center_of(req))
                q = req.get("textQuery")
                if q:  # 글 검색: 첫 결과를 찾는 이름·중심 좌표와 같게(저장 장소 맞추기가 한 곳으로 정해지게)
                    lat, lng = center_of(req)
                    places[0].update({"id": "t700-g-text-%d" % (sum(map(ord, q)) % POOL), "displayName": {"text": q, "languageCode": "ko"},
                                      "location": {"latitude": lat, "longitude": lng}})
                return self.send_json(200, {"places": places}, DELAY["google_places"])
            if path.startswith("/v1/places/") and "/photos/" not in path and not path.endswith("/media"):
                count("google_details")
                pid = path.rsplit("/", 1)[-1]
                return self.send_json(200, {"id": pid, "nationalPhoneNumber": "02-000-0000",
                                            "reviews": [{"text": {"text": "합성 리뷰 %d" % k}, "rating": 4 + k % 2} for k in range(3)]},
                                      DELAY["google_places"])
        if host == "exp.host":
            count("expo_push")
            try:
                n = len(json.loads(raw or b"[]"))
            except (ValueError, TypeError):
                n = 1
            return self.send_json(200, {"data": [{"status": "ok", "id": "t700-%d" % k} for k in range(max(n, 1))]}, DELAY["expo"])
        if host in PUSH_HOSTS or host.endswith(".push.apple.com") or host.endswith(".notify.windows.com"):
            count("web_push")
            time.sleep(DELAY["webpush"] / 1000.0)
            self.send_response(201)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        if host == "api.openweathermap.org":
            count("openweather")
            return self.send_json(200, weather_forecast(), DELAY["weather"])
        if host == "openapi.seoul.go.kr":
            count("seoul_congestion")
            return self.send_json(200, {"CITYDATA": {"LIVE_PPLTN_STTS": [{"AREA_CONGEST_LVL": "보통",
                                                                         "AREA_CONGEST_MSG": "합성 혼잡도"}]}}, DELAY["seoul"])
        if host in ("kauth.kakao.com", "kapi.kakao.com"):
            count("kakao_login")
            return self.send_json(401, {"msg": "fake: not used in load test"}, DELAY["misc"])
        if host.endswith("posthog.com") or host.endswith("workers.dev"):
            count("telemetry")
            return self.send_json(200, {"status": 1}, DELAY["misc"])
        known = {"dapi.kakao.com", "img.fakecdn.test", "blog.fakeblog.test", "generativelanguage.googleapis.com",
                 "places.googleapis.com"}
        if host not in known:
            count("unknown_host:" + host)
            return self.send_json(404, {"error": "fake server: unknown host"})
        return base.Fake.route(self, method)

    def do_PUT(self):
        self.route("PUT")

    def do_DELETE(self):
        self.route("DELETE")

    def do_PATCH(self):
        self.route("PATCH")


def serve_tls():
    server = ThreadingHTTPServer(("0.0.0.0", 443), More)
    server.daemon_threads = True
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.environ["FAKE_CERT"], os.environ["FAKE_KEY"])
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


def serve_plain(port):
    server = ThreadingHTTPServer(("0.0.0.0", port), More)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    threading.Thread(target=serve_tls, daemon=True).start()
    threading.Thread(target=serve_plain, args=(8088,), daemon=True).start()  # 서울 열린데이터(평문 8088)
    threading.Thread(target=serve_plain, args=(80,), daemon=True).start()
    control = ThreadingHTTPServer(("0.0.0.0", 8081), More)
    control.daemon_threads = True
    print("fake_more ready; delays", json.dumps(DELAY), flush=True)
    control.serve_forever()

"""운영 기록 분포대로 응답하는 가짜 외부 API(#712). 지난 시험의 fake_more.py(고치지 않음)를 import해 지연과 실패만 바꾼다.

응답 본문과 경로는 fake_more.py 그대로다. 바꾸는 것은 세 가지다.
1. FAKE_MODE=real: 호출 종류(운영 api_call_logs의 이름)를 요청 모양으로 알아내 latency_table.py 분포에서 지연을 뽑는다.
   FAKE_MODE=fixed: fake_more.py와 똑같이 고정 지연으로 응답한다(대조).
2. real에서 기록된 실패 비율대로 한 번 시도를 503(UNAVAILABLE)으로 실패시킨다. 실패 응답도 뽑은 지연 뒤에 보낸다(실패 원인이
   기록에 없어 성공과 같은 시간으로 둔 추정).
3. 상황 덧씌우기(S2·S3): 제어 포트에 POST /__scenario로 시각표를 넣으면 그 시각부터 공급자별로 느려지게(배수) 하거나
   정한 비율로 429·500을 돌려준다. 덧씌운 실패는 200ms 뒤에 보낸다(바로 거절하는 응답으로 본 추정).

씨앗(FAKE_SEED, 기본 712)을 고정하면 종류마다 같은 순서의 값이 나온다(latency_table.Streams).
제어 포트(8081): GET /__stats(지난 도구와 같음), GET /__real(종류별 시도·실패·지연 합, 시각표), GET /__overlay(지금 덧씌우기),
GET /__draw?kind=<이름>(가짜 영상 분석의 collect·filter 한 번 시도: 상태와 지연을 정해 주고 세기만 한다),
POST /__scenario {"phases":[{"at_s":0,"name":"base","overlay":{}}, {"at_s":300,"name":"fault","overlay":{"slow":{"gemini":10}}}]}.
overlay 키: slow {공급자: 배수}, fail {공급자: 비율}. 공급자는 gemini, google, kakao.
바깥 인터넷으로는 아무 요청도 보내지 않는다. 키 값은 보지도 기록하지도 않는다.
"""
import io
import json
import os
import ssl
import sys
import threading
import time
import urllib.parse
from http.server import ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.environ.get("ALL_DIR", "/all"))
sys.path.insert(0, os.environ.get("T88_DIR", "/t88"))
import fake_more  # noqa: E402  지난 시험 도구(고치지 않음)
import latency_table as lt  # noqa: E402

base = fake_more.base
MODE = os.environ.get("FAKE_MODE", "real")
SEED = os.environ.get("FAKE_SEED", "712")
STREAMS = lt.Streams(SEED)
OVERLAY_FAIL_DELAY_MS = 200
CONTROL_PORT = int(os.environ.get("FAKE_CONTROL_PORT", "8081"))
LOCK = threading.Lock()
KIND_STATS = {}
SCENARIO = {"t0": None, "phases": [], "set_at": None}

ERRORS = {
    429: ("RESOURCE_EXHAUSTED", "Resource has been exhausted (e.g. check quota)."),
    500: ("INTERNAL", "An internal error has occurred. Please retry."),
    503: ("UNAVAILABLE", "The model is overloaded. Please try again later."),
}


def classify(host, path, query, raw):
    """운영 기록 이름. 모르면 None(고정 지연 그대로)."""
    if host == "generativelanguage.googleapis.com":
        if ":batchEmbedContents" in path:
            return "gemini place-embedding-batch"
        if ":embedContent" in path:
            return "gemini conversation-query-embedding"  # 지금 코드에서 한 문장 임베딩을 부르는 곳은 대화 요청 문장뿐
        if ":generateContent" in path or ":streamGenerateContent" in path:
            try:
                req = json.loads(raw or b"{}")
            except ValueError:
                req = {}
            if req.get("tools"):
                return "gemini conversation-turn"
            text = fake_more.all_text(req)
            for marker, kind in (("일정 초안을 짜는 도구", "gemini trip-plan.draft"),
                                 ("여행 일수와 시작 날짜를 읽어", "gemini trip-plan.parse-request"),
                                 ("선택 대상 목록:", "gemini select_place_match"),
                                 ("태깅 대상 목록:", "gemini tag_places"),
                                 ("검증 대상 목록:", "gemini verify_places"),
                                 ("왜 이 후보를 추천하는지", "gemini recommendation-explanation"),
                                 ("알아볼 수 있는 사진", "gemini place-photo-pick")):
                if marker in text:
                    return kind
            if "리뷰 목록:" in text and "highlights" in text:
                return "gemini summarize_reviews"
            if "장소 목록:" in text and "dayNumber" in text:
                return "gemini generate_itinerary"
            return None
    if host == "places.googleapis.com":
        if path == "/v1/places:searchNearby":
            return "google nearby-search-alternative"
        if path == "/v1/places:searchText":
            return "google text-search-hours"
        if path.startswith("/v1/places/") and "/photos/" not in path and not path.endswith("/media"):
            return "google place-details"
        return None
    if host == "dapi.kakao.com":
        if path == "/v2/local/search/keyword.json":
            return "kakao keyword_search_near" if "x" in query else "kakao keyword_search"
        if path == "/v2/local/search/address.json":
            return "kakao address_search"
        if path == "/v2/search/image":
            return "kakao image-search"
    return None


def overlay_now():
    with LOCK:
        t0, phases = SCENARIO["t0"], list(SCENARIO["phases"])
    if t0 is None:
        return "none", {}
    el = time.time() - t0
    cur = ("none", {})
    for p in phases:
        if el >= p.get("at_s", 0):
            cur = (p.get("name", "?"), p.get("overlay") or {})
    return cur


def note(kind, status, delay_ms, phase):
    with LOCK:
        s = KIND_STATS.setdefault(kind, {"n": 0, "delay_ms_sum": 0.0, "status": {}, "by_phase": {}})
        s["n"] += 1
        s["delay_ms_sum"] += delay_ms
        s["status"][str(status)] = s["status"].get(str(status), 0) + 1
        bp = s["by_phase"].setdefault(phase, {})
        bp[str(status)] = bp.get(str(status), 0) + 1


def decide(kind, status, delay_ms):
    """(상태, 지연 ms, 실패 본문 또는 None)."""
    phase, ov = overlay_now()
    provider = kind.split(" ")[0]
    if kind in lt.TABLE:
        u_delay, fail, g, s = STREAMS.draw(kind)
    else:  # 기록 없는 호출: 고정 지연, 덧씌우기만 따른다. 같은 씨앗 열에서 덧씌우기 판정 값을 뽑는다.
        _, _, g, s = STREAMS.draw("other " + kind)
        u_delay, fail = None, False
    if MODE == "real" and u_delay is not None:
        delay_ms = u_delay
    fail_rate = (ov.get("fail") or {}).get(provider, 0.0)
    if status == 200 and g < fail_rate:
        st = 429 if s < 0.5 else 500
        note(kind, st, OVERLAY_FAIL_DELAY_MS, phase)
        return st, OVERLAY_FAIL_DELAY_MS, ERRORS[st]
    delay_ms *= (ov.get("slow") or {}).get(provider, 1)
    if MODE == "real" and status == 200 and fail:
        note(kind, 503, delay_ms, phase)
        return 503, delay_ms, ERRORS[503]
    note(kind, status, delay_ms, phase)
    return status, delay_ms, None


class Real(fake_more.More):
    def route(self, method):
        host = (self.headers.get("Host") or "").split(":")[0].lower()
        parsed = urllib.parse.urlparse(self.path)
        raw = fake_more.read_body(self) if method in ("POST", "PUT", "PATCH", "DELETE") else b""
        if self.server.server_port == CONTROL_PORT:
            return self.real_control(method, parsed.path, raw, urllib.parse.parse_qs(parsed.query))
        self._kind = classify(host, parsed.path, urllib.parse.parse_qs(parsed.query), raw)
        # fake_more.route가 본문을 다시 읽으므로 읽은 본문을 되돌려 놓는다.
        if "Transfer-Encoding" in self.headers:
            del self.headers["Transfer-Encoding"]
        if "Content-Length" in self.headers:
            del self.headers["Content-Length"]
        self.headers["Content-Length"] = str(len(raw))
        real_rfile, self.rfile = self.rfile, io.BytesIO(raw)
        try:
            return fake_more.More.route(self, method)
        finally:
            self.rfile = real_rfile  # 같은 연결의 다음 요청을 읽으려면 원래 흐름으로 되돌려야 한다

    def send_json(self, status, body, delay_ms=0):
        kind = getattr(self, "_kind", None)
        if kind is None or self.server.server_port == CONTROL_PORT:
            return base.Fake.send_json(self, status, body, delay_ms)
        st, delay, err = decide(kind, status, delay_ms)
        if err is None:
            return base.Fake.send_json(self, st, body, delay)
        name, msg = err
        return base.Fake.send_json(self, st, {"error": {"code": st, "message": msg, "status": name}}, delay)

    def real_control(self, method, path, raw, query):
        if path == "/__real":
            with LOCK:
                out = {"mode": MODE, "seed": SEED, "kinds": json.loads(json.dumps(KIND_STATS)),
                       "scenario": dict(SCENARIO), "now": time.time()}
            return base.Fake.send_json(self, 200, out)
        if path == "/__overlay":
            name, ov = overlay_now()
            return base.Fake.send_json(self, 200, {"mode": MODE, "phase": name, "overlay": ov})
        if path == "/__draw":
            # 가짜 영상 분석(fake_pipeline_real.py)이 collect·filter 한 번 시도의 결과를 여기서 받는다(같은 씨앗 열, 같은 덧씌우기,
            # 같은 통계). 지연은 분석 쪽이 직접 기다린다.
            kind = (query.get("kind") or [""])[0]
            if kind not in lt.TABLE:
                return base.Fake.send_json(self, 400, {"error": "kind"})
            st, delay, _ = decide(kind, 200, 0)
            return base.Fake.send_json(self, 200, {"status": st, "ms": delay})
        if path == "/__scenario" and method == "POST":
            try:
                phases = json.loads(raw or b"{}").get("phases") or []
            except ValueError:
                return base.Fake.send_json(self, 400, {"error": "json"})
            now = time.time()
            with LOCK:
                SCENARIO.update({"t0": now, "set_at": now, "phases": phases,
                                 "planned_epochs": [{"name": p.get("name"), "epoch": now + p.get("at_s", 0)} for p in phases]})
            return base.Fake.send_json(self, 200, {"t0": now, "phases": phases})
        return self.control(path)


class Server(ThreadingHTTPServer):
    """연결 대기열을 크게. 표준 값(5)이면 동시에 몰린 연결이 대기열에서 밀려 다시 보내기까지 기다려 지연이 늘었다(M1 첫 시도, README 4.2)."""
    request_queue_size = 1024
    daemon_threads = True


def serve_tls():
    server = Server(("0.0.0.0", 443), Real)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.environ["FAKE_CERT"], os.environ["FAKE_KEY"])
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


def serve_plain(port):
    server = Server(("0.0.0.0", port), Real)
    server.serve_forever()


if __name__ == "__main__":
    if os.environ.get("FAKE_CERT"):
        threading.Thread(target=serve_tls, daemon=True).start()
    for p in [int(x) for x in os.environ.get("FAKE_PLAIN_PORTS", "8088,80").split(",") if x]:
        threading.Thread(target=serve_plain, args=(p,), daemon=True).start()
    control = Server(("0.0.0.0", CONTROL_PORT), Real)
    print("fake_real ready; mode", MODE, "seed", SEED, flush=True)
    control.serve_forever()

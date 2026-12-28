"""T89 외부 호출 관문(real 모드). 표준 라이브러리만. T83 egress_gate.py(docs/memory-diet/07-memory-aware-limits)를 줄여 다시 썼다.

앱 컨테이너의 /etc/hosts(extra_hosts)가 Gemini·Google·카카오 이름을 이 컨테이너로 보낸다. 여기서 TLS를 끝내고 요청을 하나씩 센 뒤
실제 서버(https://<같은 이름>)로 그대로 보내고 실제 응답을 그대로 돌려준다. 가짜 성공 응답은 만들지 않는다.

규칙(PRD 10·11절):
- Gemini(generativelanguage.googleapis.com): 실제 서버가 429를 한 번이라도 돌려주면 정지 상태로 바꾸고, 그 뒤 Gemini 요청은
  보내지 않고 403으로 거절한다. 정지는 /resume-gemini(다음 초기화 KST 17시 뒤 사람이 판단)로만 풀린다. GEMINI_CAP>0이면 누적 상한.
- Google(places.googleapis.com, maps.googleapis.com): 누적 GOOGLE_CAP건까지만 보낸다(기본 0 = 보내지 않음). 넘으면 403.
  상한은 이번 달 남은 무료 양에서 정한다(harness.py up --google-cap). 상한에 닿으면 status의 google_cap_reached가 true.
- 카카오(dapi.kakao.com): 누적 KAKAO_CAP건까지(무료 일 10만 건 중 안전 상한, 기본 5000).
- 누적은 /state/ledger.json에 남아 컨테이너를 다시 띄워도 이어진다(harness.py는 결과 폴더마다 새 상태 폴더를 쓴다).

기록: /state/requests.jsonl에 시각·이름·방식·경로(쿼리 문자열 제외)·결정·상태·시간만. 헤더와 쿼리(키가 있을 수 있음)는 쓰지 않는다.
제어(평문 8080, 127.0.0.1:19383로만 공개): GET /status, POST /resume-gemini.
"""
from __future__ import annotations

import http.client
import http.server
import json
import os
import ssl
import threading
import time
from pathlib import Path

GEMINI = "generativelanguage.googleapis.com"
GOOGLE = frozenset({"places.googleapis.com", "maps.googleapis.com"})
KAKAO = "dapi.kakao.com"
HOP_BY_HOP = frozenset({"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
                        "trailers", "transfer-encoding", "upgrade", "proxy-connection", "host", "content-length",
                        "accept-encoding"})
UPSTREAM_TIMEOUT_S = 180


def env_int(name: str, default: int) -> int:
    try:
        return max(0, int(os.environ.get(name, default)))
    except ValueError:
        return 0


GOOGLE_CAP = env_int("GOOGLE_CAP", 0)
KAKAO_CAP = env_int("KAKAO_CAP", 5000)
GEMINI_CAP = env_int("GEMINI_CAP", 0)
STATE = Path(os.environ.get("GATE_STATE_DIR", "/state"))
LOCK = threading.Lock()


def load_ledger() -> dict:
    path = STATE / "ledger.json"
    if path.exists():
        return json.loads(path.read_text())
    return {"gemini": 0, "google": 0, "kakao": 0, "refused": 0, "gemini_429": 0, "gemini_stopped_at": None,
            "status": {}}


LEDGER = load_ledger()


def save_ledger() -> None:
    tmp = STATE / "ledger.json.tmp"
    tmp.write_text(json.dumps(LEDGER, ensure_ascii=False, indent=1))
    tmp.replace(STATE / "ledger.json")


def log(entry: dict) -> None:
    with open(STATE / "requests.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")


def kind_of(host: str) -> str | None:
    if host == GEMINI:
        return "gemini"
    if host in GOOGLE:
        return "google"
    if host == KAKAO:
        return "kakao"
    return None


def decide(kind: str) -> str | None:
    """보내도 되면 None, 안 되면 거절 사유. LOCK 안에서 부른다. 보낼 때 누적을 먼저 올린다(실패한 호출도 1건)."""
    if kind == "gemini":
        if LEDGER["gemini_stopped_at"]:
            return "gemini stopped after 429"
        if GEMINI_CAP and LEDGER["gemini"] >= GEMINI_CAP:
            return "gemini cap"
    elif kind == "google":
        if LEDGER["google"] >= GOOGLE_CAP:
            return "google cap"
    elif kind == "kakao" and LEDGER["kakao"] >= KAKAO_CAP:
        return "kakao cap"
    LEDGER[kind] += 1
    return None


def read_body(rfile, headers) -> bytes | None:
    """요청 본문을 읽는다. 앱의 Google 클라이언트(JDK HttpClient + RestClient)는 길이를 모르는 JSON 본문을
    Transfer-Encoding: chunked로 보낸다. Content-Length만 읽으면 본문이 비어 Google이 400을 돌려준다(T90 a-real 300건)."""
    if "chunked" in (headers.get("Transfer-Encoding") or "").lower():
        parts = []
        while True:
            size = int(rfile.readline().split(b";")[0].strip() or b"0", 16)
            if size == 0:
                while rfile.readline() not in (b"\r\n", b"\n", b""):  # 끝 트레일러
                    pass
                return b"".join(parts)
            parts.append(rfile.read(size))
            rfile.readline()  # 조각 뒤 CRLF
    length = int(headers.get("Content-Length") or 0)
    return rfile.read(length) if length else None


def status() -> dict:
    with LOCK:
        snap = json.loads(json.dumps(LEDGER))
    snap.update({"google_cap": GOOGLE_CAP, "kakao_cap": KAKAO_CAP, "gemini_cap": GEMINI_CAP,
                 "google_cap_reached": snap["google"] >= GOOGLE_CAP,
                 "gemini_stopped": bool(snap["gemini_stopped_at"])})
    return snap


class Proxy(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 기본 로그는 쿼리 문자열을 남기므로 끈다.
        return

    def reply(self, code: int, body: bytes, content_type: str = "application/json", headers=None) -> None:
        self.send_response(code)
        for k, v in headers or []:
            self.send_header(k, v)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def handle_any(self) -> None:
        body = read_body(self.rfile, self.headers)
        if self.server.server_port == 8080:
            return self.control()
        host = (self.headers.get("Host") or "").split(":")[0]
        path_only = self.path.split("?")[0]
        kind = kind_of(host)
        started = time.time()
        entry = {"t": round(started, 3), "host": host, "method": self.command, "path": path_only,
                 "req_bytes": len(body or b"")}
        if kind is None:
            entry.update(decision="refused", reason="unknown host")
            log(entry)
            return self.reply(421, b'{"error":"t89 gate: unknown host"}')
        with LOCK:
            reason = decide(kind)
            if reason:
                LEDGER["refused"] += 1
                save_ledger()
        if reason:
            entry.update(decision="refused", reason=reason)
            log(entry)
            return self.reply(403, json.dumps({"error": f"t89 gate: {reason}"}).encode())
        headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP_BY_HOP}
        headers["Host"] = host
        code, data, out_headers = 502, b'{"error":"t89 gate: upstream failed"}', []
        try:
            conn = http.client.HTTPSConnection(host, 443, timeout=UPSTREAM_TIMEOUT_S, context=ssl.create_default_context())
            conn.request(self.command, self.path, body=body, headers=headers)
            resp = conn.getresponse()
            code, data = resp.status, resp.read()
            out_headers = [(k, v) for k, v in resp.getheaders()
                           if k.lower() not in HOP_BY_HOP and k.lower() != "content-type"]
            content_type = resp.getheader("Content-Type", "application/octet-stream")
            conn.close()
        except Exception as e:  # 실제 서버 연결 실패. 앱에는 502로 알린다.
            entry["error"] = type(e).__name__
            content_type = "application/json"
        with LOCK:
            LEDGER["status"][f"{kind}:{code}"] = LEDGER["status"].get(f"{kind}:{code}", 0) + 1
            if kind == "gemini" and code == 429:
                LEDGER["gemini_429"] += 1
                if not LEDGER["gemini_stopped_at"]:
                    LEDGER["gemini_stopped_at"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
                    print("egress_gate: Gemini 429 -> Gemini 정지. 분석 부하를 멈추고 매니저에게 알린다.", flush=True)
            save_ledger()
        entry.update(decision="forwarded", status=code, ms=round((time.time() - started) * 1000))
        log(entry)
        self.reply(code, data, content_type, out_headers)

    def control(self) -> None:
        if self.command == "GET" and self.path == "/status":
            return self.reply(200, json.dumps(status(), ensure_ascii=False).encode())
        if self.command == "POST" and self.path == "/resume-gemini":
            with LOCK:
                LEDGER["gemini_stopped_at"] = None
                save_ledger()
            return self.reply(200, json.dumps(status(), ensure_ascii=False).encode())
        return self.reply(404, b"{}")

    do_GET = handle_any
    do_POST = handle_any
    do_PUT = handle_any
    do_PATCH = handle_any
    do_DELETE = handle_any


def serve_tls() -> None:
    server = http.server.ThreadingHTTPServer(("0.0.0.0", 443), Proxy)
    server.daemon_threads = True
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.environ["GATE_CERT"], os.environ["GATE_KEY"])
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


if __name__ == "__main__":
    STATE.mkdir(parents=True, exist_ok=True)
    save_ledger()
    threading.Thread(target=serve_tls, daemon=True).start()
    control = http.server.ThreadingHTTPServer(("0.0.0.0", 8080), Proxy)
    control.daemon_threads = True
    print(f"egress_gate: 시작. 상한 google {GOOGLE_CAP}, kakao {KAKAO_CAP}, gemini {GEMINI_CAP or '없음'}", flush=True)
    control.serve_forever()

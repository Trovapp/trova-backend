"""T83 외부 호출 관문(egress gate) — 본 실험에서 Gemini·Google 호출이 승인 범위를 넘지 않게 막는다. 표준 라이브러리만.

왜 관문인가(근거):
- 복제 DB의 api_call_logs는 호출 1건을 한 줄로 남기고 재시도 횟수(파이썬 attempts)는 칸이 없어 실제 HTTP 요청 수보다 적게 센다.
  또 기록은 호출이 끝난 뒤에 남으므로 "넘기 전에 멈춤"을 할 수 없다.
- 그래서 앱 컨테이너의 /etc/hosts(extra_hosts)로 Gemini·Google·카카오 이름만 이 컨테이너로 보내고, 여기서 TLS를 끝낸 뒤
  HTTP 요청 하나하나를 센다. 보내기 전에 몫을 확인해, 몫이 없으면 실제 서버로 보내지 않고 403으로 거절한다(가짜 성공 응답은 없다).
  허용된 요청은 실제 서버(https://<같은 이름>)로 그대로 보내고 실제 응답을 그대로 돌려준다.

규칙:
- generativelanguage.googleapis.com(Gemini): 실험 전체 누적(ledger.json, 회차·컨테이너가 바뀌어도 이어짐) < 전체 상한이고
  지금 단계 사용 < 단계 몫일 때만 보낸다. 세는 시점은 보내기 직전(실패한 호출도 1건). 전체 상한은 환경 변수로 줄일 수만 있고
  APPROVED_GEMINI_MAX(120, 2026-12-11 승인 범위)를 넘길 수 없다. 단계 몫의 기본값은 0이다(실행기가 단계마다 정해 준다).
- places.googleapis.com·maps.googleapis.com(Google): 절대 보내지 않는다. 한 건이라도 오면 정지 상태로 바꾸고(이후 Gemini도 모두 거절)
  실행기가 /status를 보고 부하·앱을 즉시 멈춘다.
- dapi.kakao.com(카카오): 세고 보낸다(무료 쿼터 일 10만 — 안전 상한 KAKAO_CAP, 기본 3000).
- 그 밖의 이름: 보내지 않는다(421).

기록: /state/requests.jsonl에 시각·이름·방식·경로(쿼리 문자열 제외)·호출 주체(UA로 python/java 구분)·결정·상태·시간·바이트만 쓴다.
헤더와 쿼리 문자열(키가 들어 있을 수 있음)은 어디에도 쓰지 않는다.

제어(평문 HTTP, 컨테이너망·127.0.0.1에만): GET /status, POST /stage {"name": "...", "allowance": n}, POST /stop {"reason": "..."}.
사용: python3 egress_gate.py   (환경 변수 GATE_CERT·GATE_KEY·GATE_STATE_DIR·GEMINI_GLOBAL_CAP·KAKAO_CAP)
"""
from __future__ import annotations

import http.client
import http.server
import json
import os
import ssl
import sys
import threading
import time
from pathlib import Path

APPROVED_GEMINI_MAX = 120  # 승인 범위(2026-12-11 매니저 지시: Gemini 실험 전체 최대 120회). 환경 변수로 늘릴 수 없다.
GEMINI_HOSTS = frozenset({"generativelanguage.googleapis.com"})
GOOGLE_BLOCKED_HOSTS = frozenset({"places.googleapis.com", "maps.googleapis.com"})
KAKAO_HOSTS = frozenset({"dapi.kakao.com"})
ALL_HOSTS = GEMINI_HOSTS | GOOGLE_BLOCKED_HOSTS | KAKAO_HOSTS
HOP_BY_HOP = frozenset({"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
                        "trailers", "transfer-encoding", "upgrade", "proxy-connection"})
UPSTREAM_TIMEOUT_S = 180


def caller_of(user_agent: str) -> str:
    ua = (user_agent or "").lower()
    if "python-urllib" in ua or "python-requests" in ua or "httpx" in ua:
        return "python"
    if "java" in ua or "google-genai" in ua or "apache-httpclient" in ua or "reactor" in ua or "okhttp" in ua:
        return "java"
    return "other"


def clamp_global_cap(raw: str | int | None) -> int:
    """환경 변수 값을 0..APPROVED_GEMINI_MAX로 자른다. 숫자가 아니면 0(안전 쪽)."""
    try:
        value = int(raw)
    except (TypeError, ValueError):
        return 0
    return max(0, min(value, APPROVED_GEMINI_MAX))


class Ledger:
    """누적·단계 사용량과 정지 상태. decide()는 잠금 안에서 세고(보내기 전 예약) 바로 파일에 쓴다."""

    def __init__(self, state_dir: Path, global_cap: int, kakao_cap: int):
        self.state_dir = state_dir
        self.path = state_dir / "ledger.json"
        self.lock = threading.Lock()
        self.global_cap = clamp_global_cap(global_cap)
        self.kakao_cap = max(0, int(kakao_cap))
        saved = {}
        if self.path.exists():
            saved = json.loads(self.path.read_text(encoding="utf-8"))
        self.total = {
            "gemini_forwarded": int(saved.get("gemini_forwarded", 0)),
            "gemini_blocked": int(saved.get("gemini_blocked", 0)),
            "google_attempts": int(saved.get("google_attempts", 0)),
            "kakao_forwarded": int(saved.get("kakao_forwarded", 0)),
        }
        self.history = list(saved.get("stages", []))
        self.stage = self._new_stage("boot", 0)
        self.stopped: str | None = None
        self._persist()

    @staticmethod
    def _new_stage(name: str, allowance: int) -> dict:
        return {"name": name, "allowance": max(0, int(allowance)), "started": time.time(), "gemini_forwarded": 0,
                "gemini_blocked": 0, "gemini_by_caller": {}, "google_attempts": 0, "kakao_forwarded": 0, "kakao_blocked": 0}

    def _persist(self) -> None:
        data = dict(self.total, global_cap=self.global_cap, updated=time.time(), stages=self.history[-200:])
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
        os.replace(tmp, self.path)

    def remaining_global(self) -> int:
        return max(0, self.global_cap - self.total["gemini_forwarded"])

    def set_stage(self, name: str, allowance: int) -> dict:
        with self.lock:
            self._close_stage()
            # 단계 몫은 남은 전체 몫보다 클 수 없다.
            self.stage = self._new_stage(name, min(max(0, int(allowance)), self.remaining_global()))
            self._persist()
            return self.snapshot_locked()

    def _close_stage(self) -> None:
        if self.stage and (self.stage["gemini_forwarded"] or self.stage["gemini_blocked"] or self.stage["google_attempts"]
                           or self.stage["kakao_forwarded"] or self.stage["name"] != "boot"):
            self.history.append(dict(self.stage, ended=time.time()))

    def stop(self, reason: str) -> None:
        with self.lock:
            if not self.stopped:
                self.stopped = reason
            self._persist()

    def decide(self, host: str, caller: str) -> tuple[bool, str]:
        """보낼지 결정하고 센다. (보냄 여부, 이유)."""
        with self.lock:
            stage = self.stage
            if host in GOOGLE_BLOCKED_HOSTS:
                self.total["google_attempts"] += 1
                stage["google_attempts"] += 1
                if not self.stopped:
                    self.stopped = f"Google 호출 시도({host})"
                self._persist()
                return False, "google-blocked"
            if host in GEMINI_HOSTS:
                reason = None
                if self.stopped:
                    reason = "stopped"
                elif self.total["gemini_forwarded"] >= self.global_cap:
                    reason = "global-cap"
                elif stage["gemini_forwarded"] >= stage["allowance"]:
                    reason = "stage-allowance"
                if reason:
                    self.total["gemini_blocked"] += 1
                    stage["gemini_blocked"] += 1
                    self._persist()
                    return False, reason
                self.total["gemini_forwarded"] += 1
                stage["gemini_forwarded"] += 1
                stage["gemini_by_caller"][caller] = stage["gemini_by_caller"].get(caller, 0) + 1
                self._persist()
                return True, "gemini-ok"
            if host in KAKAO_HOSTS:
                if self.total["kakao_forwarded"] >= self.kakao_cap:
                    stage["kakao_blocked"] += 1
                    return False, "kakao-cap"
                self.total["kakao_forwarded"] += 1
                stage["kakao_forwarded"] += 1
                self._persist()
                return True, "kakao-ok"
            return False, "unknown-host"

    def snapshot_locked(self) -> dict:
        return {"total": dict(self.total), "global_cap": self.global_cap, "remaining_global": self.remaining_global(),
                "stage": dict(self.stage, gemini_by_caller=dict(self.stage["gemini_by_caller"])),
                "stopped": self.stopped, "approved_max": APPROVED_GEMINI_MAX, "t": time.time()}

    def snapshot(self) -> dict:
        with self.lock:
            return self.snapshot_locked()


LEDGER: Ledger | None = None
LOG_LOCK = threading.Lock()


def log_request(row: dict) -> None:
    with LOG_LOCK:
        with (LEDGER.state_dir / "requests.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")


class ProxyHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    upstream_ctx = ssl.create_default_context()

    def setup(self):
        self.request.settimeout(UPSTREAM_TIMEOUT_S)
        self.request.do_handshake()  # 받는 스레드에서 TLS를 끝낸다(느린 연결이 accept를 막지 않게)
        super().setup()

    def log_message(self, fmt, *args):  # 기본 접근 로그는 쿼리 문자열을 남기므로 끈다
        return

    def _read_body(self) -> bytes | None:
        length = self.headers.get("Content-Length")
        if length is not None:
            return self.rfile.read(int(length))
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            chunks = []
            while True:
                size = int(self.rfile.readline().split(b";", 1)[0].strip() or b"0", 16)
                if size == 0:
                    while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                        pass
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            return b"".join(chunks)
        return None

    def _refuse(self, status: int, reason: str) -> None:
        body = json.dumps({"error": {"code": status, "status": "PERMISSION_DENIED",
                                     "message": f"t83 egress gate refused: {reason}"}}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _proxy(self):
        t0 = time.time()
        host = (self.headers.get("Host") or "").split(":", 1)[0].strip().lower()
        caller = caller_of(self.headers.get("User-Agent", ""))
        path_only = self.path.split("?", 1)[0]
        body = self._read_body()
        allowed, reason = LEDGER.decide(host, caller)
        row = {"t": t0, "host": host, "method": self.command, "path": path_only, "caller": caller,
               "decision": reason, "req_bytes": len(body or b"")}
        if not allowed:
            self._refuse(421 if reason == "unknown-host" else 403, reason)
            log_request(dict(row, status=None, ms=round((time.time() - t0) * 1000)))
            return
        status, resp_bytes = None, 0
        try:
            conn = http.client.HTTPSConnection(host, 443, timeout=UPSTREAM_TIMEOUT_S, context=self.upstream_ctx)
            headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP_BY_HOP and k.lower() != "content-length"}
            if body is not None:
                headers["Content-Length"] = str(len(body))
            conn.request(self.command, self.path, body=body, headers=headers)
            resp = conn.getresponse()
            status = resp.status
            self.send_response_only(resp.status, resp.reason)
            length = resp.getheader("Content-Length")
            for k, v in resp.getheaders():
                if k.lower() not in HOP_BY_HOP and k.lower() != "content-length":
                    self.send_header(k, v)
            if self.command == "HEAD" or resp.status in (204, 304):
                self.send_header("Content-Length", "0" if length is None else length)
                self.end_headers()
            elif length is not None:
                self.send_header("Content-Length", length)
                self.end_headers()
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    resp_bytes += len(chunk)
                    self.wfile.write(chunk)
            else:  # 길이를 모르면(스트리밍) 받는 대로 chunked로 넘긴다
                self.send_header("Transfer-Encoding", "chunked")
                self.end_headers()
                while True:
                    chunk = resp.read1(65536)
                    if not chunk:
                        break
                    resp_bytes += len(chunk)
                    self.wfile.write(b"%x\r\n%s\r\n" % (len(chunk), chunk))
                    self.wfile.flush()
                self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
            conn.close()
        except (OSError, http.client.HTTPException) as e:
            if status is None:
                try:
                    self._refuse(502, f"upstream {type(e).__name__}")
                except OSError:
                    pass
            self.close_connection = True
            row["error"] = type(e).__name__
        log_request(dict(row, status=status, ms=round((time.time() - t0) * 1000), resp_bytes=resp_bytes))

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = _proxy


class ControlHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def _json(self, status: int, data: dict) -> None:
        body = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.startswith("/status"):
            self._json(200, LEDGER.snapshot())
        else:
            self._json(404, {"error": "not found"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        data = json.loads(self.rfile.read(length) or b"{}")
        if self.path.startswith("/stage"):
            self._json(200, LEDGER.set_stage(str(data.get("name", "stage"))[:80], int(data.get("allowance", 0))))
        elif self.path.startswith("/stop"):
            LEDGER.stop(str(data.get("reason", "runner stop"))[:200])
            self._json(200, LEDGER.snapshot())
        else:
            self._json(404, {"error": "not found"})


class ThreadingServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


def main() -> None:
    global LEDGER
    state_dir = Path(os.environ.get("GATE_STATE_DIR", "/state"))
    state_dir.mkdir(parents=True, exist_ok=True)
    raw_cap = os.environ.get("GEMINI_GLOBAL_CAP", str(APPROVED_GEMINI_MAX))
    LEDGER = Ledger(state_dir, clamp_global_cap(raw_cap), int(os.environ.get("KAKAO_CAP", "3000")))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(os.environ["GATE_CERT"], os.environ["GATE_KEY"])
    ctx.set_alpn_protocols(["http/1.1"])
    proxy = ThreadingServer(("0.0.0.0", 443), ProxyHandler)
    proxy.socket = ctx.wrap_socket(proxy.socket, server_side=True, do_handshake_on_connect=False)
    control = ThreadingServer(("0.0.0.0", 8099), ControlHandler)
    threading.Thread(target=control.serve_forever, daemon=True).start()
    snap = LEDGER.snapshot()
    print(f"egress_gate: 시작 — Gemini 누적 {snap['total']['gemini_forwarded']}/{snap['global_cap']}"
          f"(승인 상한 {APPROVED_GEMINI_MAX}), Google 시도 누적 {snap['total']['google_attempts']}, 단계 몫 0", flush=True)
    try:
        proxy.serve_forever()
    finally:
        sys.stdout.flush()


if __name__ == "__main__":
    main()

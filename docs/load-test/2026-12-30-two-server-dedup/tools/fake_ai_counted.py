"""두 서버 중복 처리 시험(#715)의 가짜 외부 API. #700 fake_more.py(읽기만)를 import해 Gemini 요청만 더 기록한다.

- Gemini 글 생성 요청마다 /shared/ai.jsonl에 한 줄: 시각, 요청 글의 TROVA_DEDUP_LINK·JOB·SERVER 표식(없으면 빈 값).
  표식이 있는 요청은 가짜 분석(fake_pipeline_counted.py)이 보낸 것이고, 없는 요청은 앱의 다른 기능(선택·검증 등)이 보낸 것이다.
- 응답과 나머지 호스트 처리는 fake_more.py 그대로다. 바깥 인터넷으로는 아무것도 보내지 않는다. 키 값은 기록하지 않는다.
"""
import io
import json
import os
import re
import ssl
import sys
import threading
import time
import urllib.parse
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.environ.get("ALL_DIR", "/all"))
import fake_more as more  # noqa: E402  #700 파일(고치지 않음)

OUT = os.path.join(os.environ.get("DEDUP_COUNT_DIR", "/shared"), "ai.jsonl")
WRITE = threading.Lock()
MARK = re.compile(r"TROVA_DEDUP_(LINK|JOB|SERVER)=(\S+)")


class Counted(more.More):
    def route(self, method):
        host = (self.headers.get("Host") or "").split(":")[0].lower()
        path = urllib.parse.urlparse(self.path).path
        if method == "POST" and host == "generativelanguage.googleapis.com" and ":generateContent" in path \
                and self.server.server_port != 8081:
            raw = more.read_body(self)
            marks = {}
            try:
                marks = {k.lower(): v for k, v in MARK.findall(more.all_text(json.loads(raw or b"{}")))}
            except ValueError:
                pass
            with WRITE, open(OUT, "a", encoding="utf-8") as f:
                f.write(json.dumps({"at": time.time(), "model": path.split("/")[-1].split(":")[0], **marks},
                                   ensure_ascii=False) + "\n")
            # fake_more.route가 본문을 다시 읽으므로 읽은 본문을 되돌려 둔다(chunked 머리는 지운다).
            self.rfile = io.BytesIO(raw)
            if "Transfer-Encoding" in self.headers:
                del self.headers["Transfer-Encoding"]
            del self.headers["Content-Length"]
            self.headers["Content-Length"] = str(len(raw))
        return more.More.route(self, method)


def serve_tls():
    server = ThreadingHTTPServer(("0.0.0.0", 443), Counted)
    server.daemon_threads = True
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.environ["FAKE_CERT"], os.environ["FAKE_KEY"])
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


if __name__ == "__main__":
    threading.Thread(target=serve_tls, daemon=True).start()
    control = ThreadingHTTPServer(("0.0.0.0", 8081), Counted)
    control.daemon_threads = True
    print("fake_ai_counted ready", flush=True)
    control.serve_forever()

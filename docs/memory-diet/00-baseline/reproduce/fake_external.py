"""가짜 외부 API 서버(#587). 실제 Gemini·Google Places·카카오·이미지 서버 대신 같은 모양의 응답을 지연을 두고 돌려준다.

- 443(TLS): 앱이 부르는 실제 호스트 이름으로 받는다(compose 네트워크 별칭). 인증서는 run_all.sh가 만든 자체 서명이며 복제 앱만 신뢰한다.
- 8081(평문, 127.0.0.1로만 공개): /__stats 호출 수, /__probe 앱 health 확인(앱은 내부망에만 있어 직접 못 부른다).
- 바깥 인터넷으로는 아무 요청도 보내지 않는다. 키 값은 보지도 기록하지도 않는다.

지연 기본값(밀리초)은 지난 실측에 맞췄다(README "가짜 외부 API"): 카카오 키워드 175(2026-11-25 실측 174.85),
카카오 이미지 검색 200, 이미지 받기 150, Gemini 사진 고르기 3000, Gemini 임베딩 300, Google Places 250.
"""
import json
import os
import ssl
import struct
import threading
import time
import urllib.parse
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DELAY = {
    "kakao_keyword": int(os.environ.get("FAKE_KAKAO_MS", "175")),
    "kakao_image": int(os.environ.get("FAKE_KAKAO_IMAGE_MS", "200")),
    "image": int(os.environ.get("FAKE_IMAGE_MS", "150")),
    "gemini_generate": int(os.environ.get("FAKE_GEMINI_MS", "3000")),
    "gemini_embed": int(os.environ.get("FAKE_EMBED_MS", "300")),
    "google_places": int(os.environ.get("FAKE_PLACES_MS", "250")),
}
STATS = {}
LOCK = threading.Lock()


def count(name):
    with LOCK:
        STATS[name] = STATS.get(name, 0) + 1


def png(width, height, seed, target_kib):
    """표준 라이브러리만으로 RGB PNG를 만든다. 위쪽 몇 줄만 압축이 안 되는 무늬로 채워 파일 크기를 target_kib 근처로 맞춘다
    (한 줄 약 3.5KiB, 나머지 줄은 단색이라 거의 0). 디코딩되는 픽셀 수(1200×900)는 크기와 상관없이 같다."""
    noisy_rows = min(height, max(1, target_kib * 1024 // (width * 3 + 1)))
    rows = bytearray()
    for y in range(height):
        rows.append(0)
        if y >= noisy_rows:
            rows += bytes((y & 255, (y >> 1) & 255, 128)) * width
            continue
        for x in range(width):
            v = (x * 7 + y * 13 + seed) ^ (x * y + seed * 31)
            rows += bytes(((v) & 255, (v >> 3) & 255, (v >> 5) & 255))
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(bytes(rows), 6)) + chunk(b"IEND", b"")


IMAGE_KIB = int(os.environ.get("FAKE_IMAGE_KIB", "600"))
BIG = png(1200, 900, 7, IMAGE_KIB)
THUMB = png(240, 180, 3, 40)
STATS["png_bytes_full"] = len(BIG)
STATS["png_bytes_thumb"] = len(THUMB)


def gemini_text_response(text):
    return {
        "candidates": [{"content": {"role": "model", "parts": [{"text": text}]}, "finishReason": "STOP", "index": 0}],
        "usageMetadata": {"promptTokenCount": 1200, "candidatesTokenCount": 40, "totalTokenCount": 1240},
        "modelVersion": "fake-isolated-587",
    }


def vector(i):
    return [((i * 31 + k * 17) % 100) / 1000.0 for k in range(768)]


class Fake(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 요청 줄(쿼리 포함)을 남기지 않는다.
        return

    def send_json(self, status, body, delay_ms=0):
        if delay_ms:
            time.sleep(delay_ms / 1000.0)
        data = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=UTF-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def send_bytes(self, data, content_type, delay_ms):
        time.sleep(delay_ms / 1000.0)
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def route(self, method):
        host = (self.headers.get("Host") or "").split(":")[0]
        parsed = urllib.parse.urlparse(self.path)
        path, query = parsed.path, urllib.parse.parse_qs(parsed.query)
        raw = self.body() if method == "POST" else b""
        if self.server.server_port == 8081:
            return self.control(path)
        if host == "dapi.kakao.com" and path == "/v2/local/search/keyword.json":
            count("kakao_keyword")
            name = (query.get("query") or ["합성 장소"])[0]
            doc = {"place_name": name, "x": "126.9780", "y": "37.5665", "phone": "", "id": "1",
                   "address_name": "서울 중구 태평로1가 31", "road_address_name": "서울 중구 세종대로 110",
                   "category_name": "여행 > 관광,명소", "place_url": "https://place.map.kakao.com/1"}
            return self.send_json(200, {"documents": [doc], "meta": {"total_count": 1, "pageable_count": 1, "is_end": True}},
                                  DELAY["kakao_keyword"])
        if host == "dapi.kakao.com" and path == "/v2/local/search/address.json":
            count("kakao_address")
            return self.send_json(200, {"documents": [], "meta": {"total_count": 0, "pageable_count": 0, "is_end": True}},
                                  DELAY["kakao_keyword"])
        if host == "dapi.kakao.com" and path == "/v2/search/image":
            count("kakao_image_search")
            q = (query.get("query") or ["q"])[0]
            key = abs(hash(q)) % 10_000_000
            size = int((query.get("size") or ["30"])[0])
            docs = [{"collection": "blog", "thumbnail_url": f"https://img.fakecdn.test/t/{key}-{i}.png",
                     "image_url": f"https://img.fakecdn.test/i/{key}-{i}.png", "width": 1200, "height": 900,
                     "display_sitename": "합성블로그", "doc_url": f"https://blog.fakeblog.test/p/{key}/{i}",
                     "datetime": "2026-11-01T00:00:00.000+09:00"} for i in range(size)]
            return self.send_json(200, {"documents": docs, "meta": {"total_count": size, "pageable_count": size, "is_end": True}},
                                  DELAY["kakao_image"])
        if host == "img.fakecdn.test":
            if path.startswith("/t/"):
                count("image_thumb")
                return self.send_bytes(THUMB, "image/png", DELAY["image"])
            count("image_full")
            return self.send_bytes(BIG, "image/png", DELAY["image"])
        if host == "generativelanguage.googleapis.com":
            if ":batchEmbedContents" in path:
                count("gemini_batch_embed")
                try:
                    n = len(json.loads(raw or b"{}").get("requests", []))
                except ValueError:
                    n = 1
                return self.send_json(200, {"embeddings": [{"values": vector(i)} for i in range(max(n, 1))]}, DELAY["gemini_embed"])
            if ":embedContent" in path:
                count("gemini_embed")
                return self.send_json(200, {"embedding": {"values": vector(1)}}, DELAY["gemini_embed"])
            if ":generateContent" in path or ":streamGenerateContent" in path:
                count("gemini_generate")
                text = json.dumps({"picks": [0, 1, 2], "reasons": {"0": "외관", "1": "실내", "2": "대표 풍경"}}, ensure_ascii=False)
                return self.send_json(200, gemini_text_response(text), DELAY["gemini_generate"])
        if host == "places.googleapis.com":
            count("google_places")
            return self.send_json(200, {"photos": []} if path.startswith("/v1/places/") else {}, DELAY["google_places"])
        count("unknown")
        return self.send_json(404, {"error": "fake server: unknown route"})

    def control(self, path):
        if path == "/__stats":
            with LOCK:
                return self.send_json(200, dict(STATS))
        if path == "/__probe":
            try:
                with urllib.request.urlopen("http://app:8080/actuator/health", timeout=8) as r:
                    return self.send_json(200, {"status": r.status, "body": r.read(200).decode(errors="replace")})
            except Exception as e:  # 앱이 아직 안 떴거나 죽었음
                return self.send_json(200, {"status": 0, "error": type(e).__name__})
        return self.send_json(404, {})

    def do_GET(self):
        self.route("GET")

    def do_POST(self):
        self.route("POST")


def serve_tls():
    server = ThreadingHTTPServer(("0.0.0.0", 443), Fake)
    server.daemon_threads = True
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(os.environ["FAKE_CERT"], os.environ["FAKE_KEY"])
    server.socket = context.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


if __name__ == "__main__":
    threading.Thread(target=serve_tls, daemon=True).start()
    control = ThreadingHTTPServer(("0.0.0.0", 8081), Fake)
    control.daemon_threads = True
    print("fake external ready; png bytes", len(BIG), len(THUMB), flush=True)
    control.serve_forever()

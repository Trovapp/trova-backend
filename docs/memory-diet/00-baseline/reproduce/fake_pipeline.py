"""가짜 영상 분석(#587). 복제 앱이 pipeline-test/run_pipeline.py 대신 같은 방식(python3 <script> <url> <workDir>)으로 실행한다.

실제 분석은 yt-dlp 다운로드·Gemini 호출을 하므로 쓰지 않는다. 대신 메모리와 시간만 운영 실측에 맞춘다.
- FAKE_PIPELINE_MIB(기본 110): 운영 분석 중 파이썬 RSS 81~133MiB(docs/monitoring/2026-11-08-prod-analysis/*.jsonl)
- FAKE_PIPELINE_SECONDS(기본 25): 운영 분석 실측 중앙값 26초(config/AsyncConfig.java 주석)
출력은 PipelineOutput JSON 한 개(stdout). 네트워크는 쓰지 않는다.
"""
import hashlib
import json
import os
import sys
import time

url = sys.argv[1] if len(sys.argv) > 1 else "unknown"
mib = int(os.environ.get("FAKE_PIPELINE_MIB", "110"))
seconds = float(os.environ.get("FAKE_PIPELINE_SECONDS", "25"))
started = time.time()

# 실제로 쓰는 메모리가 되도록 페이지마다 값을 쓴다.
held = bytearray(mib * 1024 * 1024)
for i in range(0, len(held), 4096):
    held[i] = 1

key = hashlib.sha1(url.encode()).hexdigest()[:8]
time.sleep(max(0.0, seconds - (time.time() - started)))
places = [
    {"name": f"합성 장소 {key}-{n}", "region": "서울", "category": "관광지", "confidence": 0.95,
     "dayNumber": None, "orderInDay": None, "nameCandidates": [], "address": None, "videoNotes": []}
    for n in range(1, 5)
]
print(json.dumps({"title": f"합성 영상 {key}", "places": places,
                  "timings": {"fake": int((time.time() - started) * 1000)},
                  "resources": {"maxRssKib": mib * 1024}}, ensure_ascii=False))

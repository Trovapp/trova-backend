"""두 서버 중복 처리 시험(#715)의 가짜 영상 분석. 앱이 run_pipeline.py 대신 같은 방식(python3 <script> <url> <workDir>)으로 부른다.

T88 fake_pipeline.py와 같은 일을 하고, 세는 데 필요한 것만 더한다.
- 시작과 끝을 /shared/runs/ 아래 기록 하나당 파일 하나로 남긴다(서버 이름, 작업 id, 링크, pid, 시각). 끝 기록이 없으면 도중에 죽은 실행이다.
  처음에는 /shared/runs.jsonl 한 파일에 두 컨테이너가 덧붙였는데, Windows 폴더 연결에서 줄이 사라졌다(두 대 시도 B의 M1에서 시작 31건 중 3건).
- 실제 분석이 Gemini를 부르는 자리에 가짜 Gemini(mock)를 한 번 부른다. 요청 글에 링크와 작업 id 표식을 넣어
  가짜 AI 서버가 링크별로 셀 수 있게 한다. 응답 내용은 쓰지 않는다.
작업 id는 앱이 넘기는 작업 폴더 이름(job-<id>)에서 읽는다. 네트워크는 가짜 외부 API 주소로만 나간다.
"""
import hashlib
import json
import os
import socket
import sys
import time
import urllib.request

url = sys.argv[1] if len(sys.argv) > 1 else "unknown"
work_dir = sys.argv[2] if len(sys.argv) > 2 else ""
job = os.path.basename(work_dir.rstrip("/")).replace("job-", "") or "unknown"
server = os.environ.get("DEDUP_SERVER_NAME", socket.gethostname())
out = os.path.join(os.environ.get("DEDUP_COUNT_DIR", "/shared"), "runs")
mib = int(os.environ.get("FAKE_PIPELINE_MIB", "60"))
seconds = float(os.environ.get("FAKE_PIPELINE_SECONDS", "10"))
started = time.time()


def note(event, **extra):
    row = {"event": event, "server": server, "job": job, "url": url, "pid": os.getpid(), "at": time.time()}
    row.update(extra)
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, f"{server}-{job}-{os.getpid()}-{int(time.time() * 1000)}-{event}.json")
    with open(path + ".tmp", "w", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False))
    os.replace(path + ".tmp", path)


note("start")
held = bytearray(mib * 1024 * 1024)
for i in range(0, len(held), 4096):
    held[i] = 1

ai_status = 0
try:
    body = json.dumps({"contents": [{"role": "user", "parts": [
        {"text": f"TROVA_DEDUP_LINK={url} TROVA_DEDUP_JOB={job} TROVA_DEDUP_SERVER={server} 영상 속 장소를 뽑아 주세요"}]}]}).encode()
    req = urllib.request.Request(
        "https://generativelanguage.googleapis.com/v1beta/models/fake-extract:generateContent",
        data=body, headers={"Content-Type": "application/json", "x-goog-api-key": os.environ.get("GEMINI_API_KEY", "")})
    with urllib.request.urlopen(req, timeout=30) as r:
        r.read()
        ai_status = r.status
except Exception as e:  # 가짜 AI 실패는 기록만 하고 분석은 계속한다(세는 데만 쓰는 호출)
    ai_status = type(e).__name__

key = hashlib.sha1(url.encode()).hexdigest()[:8]
time.sleep(max(0.0, seconds - (time.time() - started)))
places = [
    {"name": f"합성 장소 {key}-{n}", "region": "서울", "category": "관광지", "confidence": 0.95,
     "dayNumber": None, "orderInDay": None, "nameCandidates": [], "address": None, "videoNotes": []}
    for n in range(1, 5)
]
note("end", ai_status=ai_status)
print(json.dumps({"title": f"합성 영상 {key}", "places": places,
                  "timings": {"fake": int((time.time() - started) * 1000)},
                  "resources": {"maxRssKib": mib * 1024}}, ensure_ascii=False))

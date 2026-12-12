#!/usr/bin/env python3
"""T87 정확도 전/후 비교 — Gemini를 쓴다. 사용자 승인 뒤 매니저가 실행한다(작업자는 실행하지 않음).

eval/extraction/reel_ab.py(#350)와 같은 틀: 평가 세트(videos.csv)의 인스타 릴스를 실제 파이프라인(run_pipeline.run)으로
전·후 한 번씩, 영상마다 순서를 번갈아(ABBA) 돌리고 answers.csv와 이름 포함 비교로 맞힌 수를 센다. 지오코딩·DB·서버 없음.
- before: PIPELINE_FRAME_KEYFRAMES=0, PIPELINE_AUDIO_COPY=0 (T87 전과 같은 Gemini 입력)
- after : 기본값(구간 안 키프레임, AAC 그대로)
결과에 영상별 프레임 방식(섞음 여부·키프레임 구간 수)·소리 파일 형식·단계 CPU를 함께 남겨 "입력이 실제로 바뀐 영상"만 따로 본다.

사용(레포 루트): GEMINI_API_KEY=... python3 docs/memory-diet/09-analysis-cpu/eval_ab.py --out docs/memory-diet/09-analysis-cpu/raw/eval-ab.json
         [--only 19,21] [--gap 20] [--max-runs 16]
"""
from __future__ import annotations

import argparse
import csv
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
PIPELINE = ROOT / "pipeline-test"
EXTRACTION = ROOT / "eval" / "extraction"
sys.path.insert(0, str(EXTRACTION))

from reel_ab import matched  # noqa: E402  (#350과 같은 맞힘 기준)

VARIANT_ENV = {
    "before": {"PIPELINE_FRAME_KEYFRAMES": "0", "PIPELINE_AUDIO_COPY": "0"},
    "after": {"PIPELINE_FRAME_KEYFRAMES": "1", "PIPELINE_AUDIO_COPY": "1"},
}

WORKER = r'''
import json, sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
import frames, run_pipeline
from stage_timer import StageTimer
url, work = sys.argv[2], Path(sys.argv[3])
mode = {"mixed": False, "keyframeSlots": 0}
original = frames._extract_mixed
def spy(video, out, picks, slots, start, width, codec):
    result = original(video, out, picks, slots, start, width, codec)
    if result is not None:
        mode["mixed"] = True
        mode["keyframeSlots"] = sum(s is not None for s in slots)
    return result
frames._extract_mixed = spy
timer = StageTimer()
out = run_pipeline.run(url, work, timer)
audio = sorted(p.name for p in work.glob("audio.*"))
print("RESULT " + json.dumps({"places": [p.get("name") for p in out.get("places", [])], "timings": timer.as_dict(),
                              "cpu": timer.cpu_dict(), "frameMode": mode, "audioFiles": audio}, ensure_ascii=False))
'''


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--gap", type=float, default=20.0, help="실행 사이 쉬는 초(무료 티어 분당 한도)")
    ap.add_argument("--only", help="영상 번호 몇 개만(쉼표)")
    ap.add_argument("--max-runs", type=int, default=16, help="파이프라인 실행 상한(실행당 Gemini 약 2회 + 재시도)")
    args = ap.parse_args()
    with open(EXTRACTION / "videos.csv", newline="") as f:
        reels = [r for r in csv.DictReader(f) if r["platform"].startswith("instagram") and r["selected"].upper() == "Y"]
    if args.only:
        keep = set(args.only.split(","))
        reels = [r for r in reels if r["video_no"] in keep]
    answers: dict[str, list[str]] = {}
    with open(EXTRACTION / "answers.csv", newline="") as f:
        for r in csv.DictReader(f):
            answers.setdefault(r["video_no"], []).append(r["place_name"])
    results, runs = [], 0
    for k, reel in enumerate(reels):
        if runs + 2 > args.max_runs:
            print(json.dumps({"stop": "max-runs", "runs": runs}), flush=True)
            break
        order = ["before", "after"] if k % 2 == 0 else ["after", "before"]
        row = {"video_no": reel["video_no"], "url": reel["url"], "answers": answers.get(reel["video_no"], [])}
        for variant in order:
            if runs:
                time.sleep(args.gap)
            runs += 1
            env = {**os.environ, **VARIANT_ENV[variant]}
            with tempfile.TemporaryDirectory(prefix="t87-ab-") as work:
                p = subprocess.run([sys.executable, "-c", WORKER, str(PIPELINE), reel["url"], work],
                                   capture_output=True, text=True, timeout=600, env=env)
            line = next((x for x in p.stdout.splitlines() if x.startswith("RESULT ")), None)
            res = json.loads(line[7:]) if line else {"error": p.stderr.strip()[-300:]}
            if line:
                res["hits"] = sum(matched(res["places"], a) for a in row["answers"])
            row[variant] = res
            print(json.dumps({"video": reel["video_no"], "variant": variant, "hits": res.get("hits"), "of": len(row["answers"]),
                              "frameMode": res.get("frameMode"), "audio": res.get("audioFiles"), "error": res.get("error")},
                             ensure_ascii=False), flush=True)
        results.append(row)
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(results, indent=2, ensure_ascii=False) + "\n")
    done = [r for r in results if "hits" in r.get("before", {}) and "hits" in r.get("after", {})]
    print(json.dumps({"runs": runs, "videos": len(done), "answers": sum(len(r["answers"]) for r in done),
                      "before": sum(r["before"]["hits"] for r in done), "after": sum(r["after"]["hits"] for r in done),
                      "afterLost": [r["video_no"] for r in done if r["after"]["hits"] < r["before"]["hits"]]},
                     ensure_ascii=False), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())

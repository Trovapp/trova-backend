"""T87 맥 Docker 조용한 단계 결과에서 분석 1건마다 CPU를 뽑는다(외부 호출 없음, 읽기만).

입력: run_t83.py 결과 폴더(raw/<이름>/) — results.json(회차·작업 id·영상)과 app-<회차>.log(앱 로그).
앱 로그 `ProcessingJob <id> Python 자원: … 자식 CPU …ms … 단계 CPU download …ms · audio …ms · frames …ms · gemini …ms`
(PipelineStageMetrics, T87)를 회차·영상별로 표로 만들고, 전(before)/후(after) 영상별 중앙값과 변화율을 붙인다.
폴백 로그(`키프레임 추출 … 예전 방식으로`, `소리 그대로 옮기기 실패`)는 회차마다 센다.

사용: python3 report_t87.py <결과 폴더>   → 표를 출력하고 <결과 폴더>/t87-cpu.md로도 쓴다.
"""
from __future__ import annotations

import json
import re
import statistics
import sys
from pathlib import Path

RESOURCE = re.compile(r"ProcessingJob (\d+) Python 자원: (.*)$")
CHILD = re.compile(r"자식 CPU (\d+)ms")
OWN = re.compile(r"Python CPU (\d+)ms")
STAGE = re.compile(r"\b(download|context|audio|frames|gemini) (\d+)ms")
FALLBACKS = {"keyframe_fallback": "예전 방식으로 다시", "audio_copy_failed": "소리 그대로 옮기기 실패"}
STAGES = ("download", "audio", "frames", "gemini")


def parse_resource(rest: str) -> dict:
    """`Python 자원:` 뒤 문자열에서 Python·자식 CPU와 단계 CPU를 읽는다. 단계 CPU가 없으면(T87 전 JAR) stages는 빈 dict."""
    out = {"python_ms": None, "child_ms": None, "stages": {}}
    m = OWN.search(rest)
    if m:
        out["python_ms"] = int(m.group(1))
    m = CHILD.search(rest)
    if m:
        out["child_ms"] = int(m.group(1))
    if "단계 CPU" in rest:
        tail = rest.split("단계 CPU", 1)[1]
        out["stages"] = {name: int(ms) for name, ms in STAGE.findall(tail)}
    return out


def parse_log(text: str) -> tuple[dict[int, dict], dict[str, int]]:
    jobs: dict[int, dict] = {}
    for line in text.splitlines():
        m = RESOURCE.search(line)
        if m:
            jobs[int(m.group(1))] = parse_resource(m.group(2))
    fallbacks = {key: text.count(needle) for key, needle in FALLBACKS.items()}
    return jobs, fallbacks


def short(url: str) -> str:
    return url.rstrip("/").rsplit("/", 1)[-1]


def collect(folder: Path) -> tuple[list[dict], dict[str, dict[str, int]]]:
    results = json.loads((folder / "results.json").read_text(encoding="utf-8"))
    rows, fallbacks = [], {}
    for stage_row in results.get("rows", []):
        run = stage_row.get("run")
        log_path = folder / f"app-{run}.log"
        parsed, fb = parse_log(log_path.read_text(encoding="utf-8")) if log_path.exists() else ({}, {})
        fallbacks[run] = fb
        for job in stage_row.get("jobs", []):
            res = parsed.get(int(job["jobId"])) if job.get("jobId") else None
            rows.append({"run": run, "jar": stage_row.get("jar"), "video": short(job.get("url", "")),
                         "status": job.get("job_status"), "done_s": job.get("done_s"), **(res or {"missing": True})})
    return rows, fallbacks


def median(values):
    values = [v for v in values if v is not None]
    return statistics.median(values) if values else None


def fmt(v):
    return "—" if v is None else f"{v:.0f}" if isinstance(v, float) else str(v)


def pct(before, after):
    if not before or after is None:
        return "—"
    return f"{(after - before) / before * 100:+.0f}%"


def render(rows: list[dict], fallbacks: dict[str, dict[str, int]]) -> str:
    lines = ["## 분석 1건마다 (자식 CPU = yt-dlp·ffmpeg·ffprobe, 단계 CPU = Python + 그 단계 자식, ms)", "",
             "| 회차 | 영상 | 상태 | 끝(초) | 자식 CPU | download | audio | frames | gemini |", "|---|---|---|---|---|---|---|---|---|"]
    for r in rows:
        st = r.get("stages", {})
        lines.append(f"| {r['run']} | {r['video']} | {r.get('status') or '—'} | {fmt(r.get('done_s'))} | {fmt(r.get('child_ms'))}"
                     + "".join(f" | {fmt(st.get(s))}" for s in STAGES) + " |")
    lines += ["", "## 영상별 중앙값 전 → 후 (DONE만)", "",
              "| 영상 | 건수 전/후 | 자식 CPU | audio | frames | audio+frames |", "|---|---|---|---|---|---|"]
    for video in dict.fromkeys(r["video"] for r in rows):
        side = {}
        for jar in ("before", "after"):
            done = [r for r in rows if r["video"] == video and r["jar"] == jar and r.get("status") == "DONE" and not r.get("missing")]
            side[jar] = {
                "n": len(done),
                "child": median(r.get("child_ms") for r in done),
                "audio": median(r.get("stages", {}).get("audio") for r in done),
                "frames": median(r.get("stages", {}).get("frames") for r in done),
                "af": median((r["stages"].get("audio", 0) + r["stages"].get("frames", 0)) if r.get("stages") else None for r in done),
            }
        b, a = side["before"], side["after"]
        cells = [f"{fmt(b[k])} → {fmt(a[k])} ({pct(b[k], a[k])})" for k in ("child", "audio", "frames", "af")]
        lines.append(f"| {video} | {b['n']}/{a['n']} | " + " | ".join(cells) + " |")
    lines += ["", "## 폴백 로그(회차별 줄 수)", "", "| 회차 | 키프레임 → 예전 방식 | 소리 옮기기 실패 |", "|---|---|---|"]
    for run, fb in fallbacks.items():
        lines.append(f"| {run} | {fb.get('keyframe_fallback', '—')} | {fb.get('audio_copy_failed', '—')} |")
    missing = [f"{r['run']}/{r['video']}" for r in rows if r.get("missing")]
    if missing:
        lines += ["", f"앱 로그에서 `Python 자원` 줄을 못 찾은 분석: {', '.join(missing)}"]
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("사용: python3 report_t87.py <결과 폴더>")
        return 2
    folder = Path(argv[1])
    rows, fallbacks = collect(folder)
    text = render(rows, fallbacks)
    (folder / "t87-cpu.md").write_text(text, encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

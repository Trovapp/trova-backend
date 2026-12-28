#!/usr/bin/env python3
"""같은 테스트(promptfooconfig.yaml)를 두 체크아웃(전/후)의 provider.py로 번갈아 돌려 결과를 JSONL로 남긴다(#623).

promptfoo·evalflow 없이 같은 provider(실제 파이프라인)와 같은 정답으로 전후를 비교할 때 쓴다. 채점은 compare_summary.cjs.
영상마다 전→후를 붙여 돌리므로 Gemini 하루 한도(429 일일)에 걸려 멈춰도 두 쪽이 같은 영상까지 비교된다.
이미 적힌 결과는 건너뛰므로 다시 실행하면 이어서 돈다.

    python3 eval/place-extract/compare_runs.py --before <main 체크아웃> --after <이 체크아웃> \
        --env-file <GEMINI_API_KEY가 든 파일> --out <결과 폴더> [--only 36,37] [--gap 5]

키는 파일에서 읽어 자식 프로세스 환경으로만 넘기고 출력·결과에 남기지 않는다. 모델은 --model(기본 gemini-3.5-flash-lite).
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

CONFIG = Path(__file__).resolve().parent / "promptfooconfig.yaml"
DESCRIPTION = re.compile(r'^\s*- description: (".*")\s*$')
QUOTED = r'"(?:[^"\\]|\\.)*"'
# answer_address(주소만 정답, 위치 채점)는 있어도 되고 없어도 된다(T76).
VARS = re.compile(rf'^\s*vars: \{{url: ({QUOTED}), expected: ({QUOTED})(?:, answer_address: ({QUOTED}))?\}}\s*$')
DAILY_QUOTA_MARKER = "GEMINI_DAILY_QUOTA_EXCEEDED"
LABELS = ("before", "after")


def load_tests(text: str | None = None) -> list[dict]:
    tests, description = [], None
    for line in (CONFIG.read_text(encoding="utf-8") if text is None else text).splitlines():
        if match := DESCRIPTION.match(line):
            description = json.loads(match.group(1))
        elif (match := VARS.match(line)) and description:
            test = {"case": description, "url": json.loads(match.group(1)), "expected": json.loads(match.group(2))}
            if match.group(3):
                test["answer_address"] = json.loads(match.group(3))
            tests.append(test)
            description = None
    return tests


def read_key(env_file: Path) -> str:
    for line in env_file.read_text(encoding="utf-8").splitlines():
        key, _, value = line.strip().partition("=")
        if key.strip() == "GEMINI_API_KEY" and value.strip():
            return value.strip().strip('"').strip("'")
    raise SystemExit(f"GEMINI_API_KEY가 없습니다: {env_file}")


def done_cases(path: Path) -> set[str]:
    if not path.exists():
        return set()
    return {json.loads(line)["case"] for line in path.read_text(encoding="utf-8").splitlines() if line.strip()}


def run_one(root: Path, url: str, env: dict) -> dict:
    started = time.monotonic()
    try:
        result = subprocess.run(
            [sys.executable, str(root / "eval" / "place-extract" / "provider.py"), "URL:" + url],
            capture_output=True, text=True, encoding="utf-8", errors="replace", env=env, cwd=root, timeout=900,
        )
        code, stdout, stderr = result.returncode, result.stdout, result.stderr
    except subprocess.TimeoutExpired:
        code, stdout, stderr = -1, "", "시간 초과(900초)"
    record = {"exitCode": code, "seconds": round(time.monotonic() - started, 1)}
    try:
        record["output"] = json.loads(stdout.strip().splitlines()[-1]) if code == 0 else None
    except (IndexError, json.JSONDecodeError):
        record["output"] = None
    traces = [json.loads(line.split(":", 1)[1]) for line in stderr.splitlines() if line.startswith("TROVA_EXTRACTION_TRACE:")]
    collect = next((t for t in traces if t.get("stage") == "collect"), {})
    record["notPlace"] = collect.get("isPlaceContent") is False
    record["collectCandidates"] = collect.get("candidates")
    record["dailyQuota"] = DAILY_QUOTA_MARKER in stderr
    record["context"] = next((line for line in stderr.splitlines() if "유튜브 참고 텍스트" in line or "게시물 설명" in line), None)
    record["geminiAttempts"] = sum(json.loads(line.split(":", 1)[1]).get("attempts", 1)
                                   for line in stderr.splitlines() if line.startswith("TROVA_API_LOG:"))
    if record["output"] is None:
        record["error"] = (stderr.strip().splitlines() or [""])[-1][:300]
    return record


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--before", type=Path, required=True)
    parser.add_argument("--after", type=Path, required=True)
    parser.add_argument("--env-file", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument("--only", default="")
    parser.add_argument("--gap", type=float, default=5.0, help="영상 사이 쉬는 초(무료 분당 한도)")
    args = parser.parse_args()

    env = {**os.environ, "GEMINI_API_KEY": read_key(args.env_file), "GEMINI_MODEL": args.model, "PYTHONUTF8": "1"}
    only = {n.strip() for n in args.only.split(",") if n.strip()}
    tests = [t for t in load_tests() if not only or t["case"].split("-", 1)[0] in only]
    roots = {"before": args.before.resolve(), "after": args.after.resolve()}
    run_all(tests, roots, args.out, env, args.model, args.gap)


def run_all(tests: list[dict], roots: dict, out: Path, env: dict, model: str, gap: float, runner=run_one) -> None:
    """영상마다 전→후를 돌려 jsonl에 붙인다. 하루 한도에 걸린 기록은 쓰지 않고 멈춘다 —
    그 결과는 한도 때문에 실패한 것이라 채점에 섞이면 안 되고, 다시 실행하면 그 영상부터 이어 돈다."""
    out.mkdir(parents=True, exist_ok=True)
    done = {label: done_cases(out / f"{label}.jsonl") for label in LABELS}
    for index, test in enumerate(tests, 1):
        for label in LABELS:
            if test["case"] in done[label]:
                continue
            record = {"case": test["case"], "url": test["url"], "expected": test["expected"], "label": label,
                      "model": model, **runner(roots[label], test["url"], env)}
            if record["dailyQuota"]:
                raise SystemExit(f"Gemini 하루 한도에 걸려 멈춤: {test['case']} {label}은 기록하지 않음 — 다시 실행하면 여기부터")
            with (out / f"{label}.jsonl").open("a", encoding="utf-8") as f:
                f.write(json.dumps(record, ensure_ascii=False) + "\n")
            print(f"[{index}/{len(tests)}] {label} {test['case']} → {record['output']} ({record['seconds']}초)", flush=True)
            time.sleep(gap)


if __name__ == "__main__":
    main()

"""고친 뒤(#718) 전후 비교용 요약. count_dedup.py가 만든 count.json과 같은 폴더의 기록만 읽는다(세는 기준은 바꾸지 않는다).

- M1 반복: 한 폴더에서 run을 여러 번 돌리면 링크의 run 표식(tag)이 달라진다. m1 링크를 표식별로 나눠
  링크 수, 잘못된 중복, 두 서버가 나눠 받은 링크, 합류·재사용을 센다.
- M2·M3 회차: 회차마다 강제 종료 시각, 다시 뜬 시각, 회차 끝 시각(모든 작업이 끝남을 3초마다 본 시각)과
  "다시 뜬 뒤 끝나기까지" 초, 종료 순간 같은 영상 분석을 기다리던 작업(합류 로그가 종료 전이고 종료 때 아직 안 끝남)이 있었는지 센다.

사용: python split_runs.py <폴더> [<폴더> ...]
"""
import json
import re
import sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path

TS = re.compile(r"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d+[+-]\d\d:\d\d)")
PARKED = re.compile(r"ProcessingJob (\d+) 같은 영상 분석\(작업 (\d+)\) 진행 중")
DONE = re.compile(r"ProcessingJob (\d+) (DONE|같은 영상 분석 결과 재사용)")


def jsonl(path):
    if not path.exists():
        return []
    return [json.loads(l) for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]


def log_times(run_dir, rx):
    out = defaultdict(list)
    for server in ("app1", "app2"):
        p = run_dir / "logs" / f"{server}.log"
        if not p.exists():
            continue
        for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
            m = rx.search(line)
            t = TS.match(line)
            if m and t:
                out[int(m.group(1))].append(datetime.fromisoformat(t.group(1)).timestamp())
    return out


def tag_of(link):
    m = re.search(r"v=([a-z]{4})", link)
    return m.group(1) if m else "?"


def summarize(run_dir):
    run_dir = Path(run_dir)
    c = json.loads((run_dir / "count.json").read_text(encoding="utf-8"))
    print(f"\n## {run_dir.name}\n")
    jobs = {str(j["id"]): j for j in json.loads((run_dir / "db" / "jobs.json").read_text(encoding="utf-8"))}
    s1 = [jobs[j] for r in c["per_link"] if r["phase"] == "s1" for j in r["jobs"] if j in jobs]
    if s1:
        first = min(datetime.fromisoformat(j["created_at"]) for j in s1)
        last = max(datetime.fromisoformat(j["updated_at"]) for j in s1)
        done = sum(1 for j in s1 if j["status"] == "DONE")
        print(f"S1: 작업 {len(s1)}개 중 DONE {done}, 첫 생성부터 마지막 갱신까지 {round((last - first).total_seconds(), 1)}초\n")
    m1 = defaultdict(lambda: defaultdict(int))
    for r in c["per_link"]:
        if r["phase"] != "m1":
            continue
        t = m1[tag_of(r["link"])]
        t["links"] += 1
        t["wrong"] += r["wrong_duplicates"]
        t["split"] += 1 if r["split"] else 0
        t["runs"] += r["runs"]
        t["allowed"] += r["allowed"]
        t["parked"] += sum(r["parked"].values())
        t["reused"] += sum(1 for v in r["reused"].values() if v)
        t["unfinished"] += len(r["unfinished_jobs"])
    if m1:
        print("| M1 반복(run 표식) | 링크 | 분석 실행 | 허용 | 잘못된 중복 | 두 서버가 나눠 받은 링크 | 합류 | 재사용 | 안 끝난 작업 |")
        print("|---|---|---|---|---|---|---|---|---|")
        for tag, t in m1.items():
            print(f"| {tag} | {t['links']} | {t['runs']} | {t['allowed']} | {t['wrong']} | {t['split']} | {t['parked']} | "
                  f"{t['reused']} | {t['unfinished']} |")
    kills = jsonl(run_dir / "kills.jsonl")
    if not kills:
        return
    parked = log_times(run_dir, PARKED)
    done = log_times(run_dir, DONE)
    subs = jsonl(run_dir / "submissions.jsonl")
    by_round = defaultdict(lambda: {})
    for k in kills:
        if k.get("phase") != "m2":
            continue
        slot = by_round[k["round"]]
        if "event" not in k and k.get("at"):
            slot["kill"] = k
        elif k.get("event") == "restarted":
            slot["restarted"] = k["at"]
        elif k.get("event") == "round-end":
            slot["end"] = k["at"]
            slot["allDone"] = k.get("allDone")
    print("\n| 회차 | 종료한 서버 | 종료 때 기다리던 작업 | 다시 뜬 뒤 끝나기까지(초) | 회차 전체(초) | 모두 끝남 |")
    print("|---|---|---|---|---|---|")
    for rnd in sorted(by_round):
        s = by_round[rnd]
        kill = s.get("kill")
        if not kill:
            continue
        jobs = {int(x["jobId"]) for x in subs if x.get("phase") == "m2" and x.get("round") == rnd and x.get("jobId")}
        waiting = sorted(j for j in jobs
                         if any(t < kill["at"] for t in parked.get(j, []))
                         and not any(t < kill["at"] for t in done.get(j, [])))
        after = round(s["end"] - s["restarted"], 1) if "end" in s and "restarted" in s else None
        first = min((x["sentAt"] for x in subs if x.get("phase") == "m2" and x.get("round") == rnd and x.get("sentAt")),
                    default=None)
        total = round(s["end"] - first, 1) if "end" in s and first else None
        print(f"| {rnd} | {kill['server']} | {len(waiting)}({','.join(map(str, waiting))}) | {after} | {total} | {s.get('allDone')} |")


if __name__ == "__main__":
    for d in sys.argv[1:]:
        summarize(d)

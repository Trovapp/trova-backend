"""두 서버 중복 처리 시험(#715)의 세는 기준. 시험을 돌리기 전에 커밋한다(기준을 결과를 보고 바꾸지 않으려고).

입력(한 회차 폴더, run_dedup.py collect가 만든다)
- submissions.jsonl  시험이 넣은 요청 한 줄씩: phase, round, link(정식 주소), user, server(받은 서버), intent, status, jobId, alreadyAnalyzed
    intent: first(처음 넣음) / resubmit(같은 사용자가 같은 링크를 다시 넣음) / reanalyze(다시 분석하기)
- kills.jsonl        강제 종료 한 줄씩: phase, round, server, at(유닉스 초), victimJob(종료 시점에 그 서버가 돌리던 작업)
- shared/runs.jsonl  가짜 분석 프로그램의 start·end(서버, 작업 id, 링크, pid, 시각)
- shared/ai.jsonl    가짜 AI(Gemini) 요청. link 표식이 있으면 가짜 분석이 보낸 것
- logs/app1.log, logs/app2.log  앱 로그(강제 종료 앞뒤를 모두 담은 docker logs)
- db/jobs.json, db/places.json, db/results.json  DB에서 뽑은 작업·작업별 장소 수·영상별 결과 수

네 가지를 따로 센다
1. 작업 id별 분석 시작 횟수: 앱 로그의 "ProcessingJob <id> 파이프라인 시작" 줄 수(서버 합)
2. 링크별 분석 프로그램 실행 횟수: runs.jsonl의 start 수
3. 링크별 가짜 AI 호출 횟수: ai.jsonl에서 그 링크 표식이 있는 요청 수(표식 없는 요청 수는 따로)
4. DB 결과 중복: 끝난 작업의 장소 수가 한 번 분석분(4곳)보다 많은 작업 수, 영상별 결과 행이 허용 수보다 많은 영상 수

구별
- 허용 실행 수(링크별) = 1 + 그 링크의 reanalyze 작업 수. reanalyze는 사용자가 일부러 다시 분석을 부른 정상 처리다.
  resubmit은 새 작업을 만들지 않아야 정상(alreadyAnalyzed)이므로 허용 수에 넣지 않는다.
- 끊긴 실행: start는 있는데 같은 서버·pid의 end가 없는 실행(그 서버가 강제 종료됐다).
- 복구 재실행: 끊긴 실행이 있던 작업이 그 뒤 다시 돈 실행. 필요한 복구일 수 있어 잘못된 중복과 따로 센다.
- 잘못된 중복(링크별) = max(0, 실행 수 - 복구 재실행 수 - 허용 실행 수).
- 같은 작업 동시 처리: 같은 작업 id의 두 실행이 시간상 겹침(끊긴 실행은 강제 종료 시각까지로 본다).
- 같은 링크 동시 분석: 다른 작업 id의 두 실행이 시간상 겹침.
- 끝나지 않은 작업: 수집 시점에 PENDING·PROCESSING인 작업.
- 받은 서버: 링크의 first 작업들을 Kafka에서 받아 처리를 시작(분석 시작·합류·재사용·건너뜀 로그)한 서버. 두 대면 "나눠 받음"과
  "한 서버가 모두 받음"으로 나눠 잘못된 중복을 따로 센다(HTTP로 받은 서버가 아니라 Kafka에서 받은 서버다).

출력: 회차 폴더의 count.json과 count.md(phase별 요약 표와 링크별 표).
사용: python count_dedup.py <회차 폴더>
"""
import json
import re
from datetime import datetime
import sys
from collections import Counter, defaultdict
from pathlib import Path

PLACES_PER_ANALYSIS = 4  # fake_pipeline_counted.py가 내는 장소 수
START = re.compile(r"ProcessingJob (\d+) 파이프라인 시작")
PARKED = re.compile(r"ProcessingJob (\d+) 같은 영상 분석\(작업 (\d+)\) 진행 중")
REUSED = re.compile(r"ProcessingJob (\d+) 같은 영상 분석 결과 재사용\(원본 작업 (\d+)\)")
SKIPPED = re.compile(r"ProcessingJob (\d+) 중복 분석 건너뜀")
REQUEUED = re.compile(r"멈춘 작업 다시 보냄: share (\d+)")


def jsonl(path):
    if not path.exists():
        return []
    rows = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if line:
            try:
                rows.append(json.loads(line))
            except ValueError:
                pass
    return rows


def load_json(path, default):
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else default


TS = re.compile(r"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d+[+-]\d\d:\d\d)")


def log_events(run_dir):
    ev = defaultdict(lambda: defaultdict(list))  # job -> kind -> [server]
    timed = defaultdict(list)  # job -> [(유닉스 초, server, kind)]
    for server in ("app1", "app2"):
        p = run_dir / "logs" / f"{server}.log"
        if not p.exists():
            continue
        for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
            for kind, rx in (("start", START), ("parked", PARKED), ("reused", REUSED), ("skipped", SKIPPED),
                             ("requeued", REQUEUED)):
                m = rx.search(line)
                if m:
                    ev[int(m.group(1))][kind].append(server)
                    t = TS.match(line)
                    if t:
                        timed[int(m.group(1))].append((datetime.fromisoformat(t.group(1)).timestamp(), server, kind))
    return ev, timed


def build_runs(rows, kills):
    """start·end를 (서버, pid, 작업)으로 짝지어 실행 목록을 만든다."""
    open_runs = {}
    runs = []
    for r in sorted(rows, key=lambda x: x["at"]):
        key = (r["server"], r["pid"], str(r["job"]))
        if r["event"] == "start":
            run = {"server": r["server"], "pid": r["pid"], "job": str(r["job"]), "url": r["url"], "start": r["at"],
                   "end": None, "interrupted": False}
            open_runs[key] = run
            runs.append(run)
        elif r["event"] == "end" and key in open_runs:
            open_runs.pop(key)["end"] = r["at"]
    for run in runs:
        if run["end"] is None:
            run["interrupted"] = True
            later = [k["at"] for k in kills if k["server"] == run["server"] and k["at"] >= run["start"]]
            run["cut"] = min(later) if later else float("inf")
    return runs


def overlap(a, b):
    a_end = a["end"] if a["end"] is not None else a.get("cut", float("inf"))
    b_end = b["end"] if b["end"] is not None else b.get("cut", float("inf"))
    return a["start"] < b_end and b["start"] < a_end


def count(run_dir):
    run_dir = Path(run_dir)
    subs = jsonl(run_dir / "submissions.jsonl")
    # kills.jsonl에는 다시 띄움·회차 끝 줄도 있다. event가 없고 서버·시각이 있는 줄만 강제 종료다.
    kill_log = jsonl(run_dir / "kills.jsonl")
    kills = [k for k in kill_log if "event" not in k and k.get("server") and k.get("at")]
    # 기록 하나당 파일(shared/runs/*.json). 예전 시도는 한 파일(shared/runs.jsonl)이라 줄이 빠졌을 수 있다(README).
    run_rows = jsonl(run_dir / "shared" / "runs.jsonl")
    for f in sorted((run_dir / "shared" / "runs").glob("*.json")) if (run_dir / "shared" / "runs").exists() else []:
        try:
            run_rows.append(json.loads(f.read_text(encoding="utf-8")))
        except ValueError:
            pass
    runs = build_runs(run_rows, kills)
    ai = jsonl(run_dir / "shared" / "ai.jsonl")
    jobs = {str(j["id"]): j for j in load_json(run_dir / "db" / "jobs.json", [])}
    places = {str(k): v for k, v in load_json(run_dir / "db" / "places.json", {}).items()}
    results = load_json(run_dir / "db" / "results.json", {})
    events, timed = log_events(run_dir)

    job_phase = {}
    for s in subs:
        if s.get("jobId") is not None and s.get("intent") != "resubmit":
            job_phase.setdefault(str(s["jobId"]), (s["phase"], s.get("round")))
    link_phase = {}
    for s in subs:
        link_phase.setdefault(s["link"], (s["phase"], s.get("round")))

    ai_by_link = Counter(a.get("link") for a in ai if a.get("link"))
    ai_unmarked = sum(1 for a in ai if not a.get("link"))
    runs_by_link = defaultdict(list)
    for r in runs:
        runs_by_link[r["url"]].append(r)

    per_link = []
    for link, (phase, rnd) in link_phase.items():
        lsubs = [s for s in subs if s["link"] == link]
        link_jobs = sorted({str(s["jobId"]) for s in lsubs if s.get("jobId") is not None and s.get("intent") != "resubmit"},
                           key=int)
        reanalyze = sum(1 for s in lsubs if s.get("intent") == "reanalyze" and s.get("jobId") is not None)
        lruns = sorted(runs_by_link.get(link, []), key=lambda r: r["start"])
        interrupted_jobs = set()
        recovery = 0
        for r in lruns:
            if r["job"] in interrupted_jobs:
                recovery += 1
            if r["interrupted"]:
                interrupted_jobs.add(r["job"])
        allowed = 1 + reanalyze
        wrong = max(0, len(lruns) - recovery - allowed)
        same_job_conc = sum(1 for i, a in enumerate(lruns) for b in lruns[i + 1:] if a["job"] == b["job"] and overlap(a, b))
        diff_job_conc = sum(1 for i, a in enumerate(lruns) for b in lruns[i + 1:] if a["job"] != b["job"] and overlap(a, b))
        starts = {j: len(events[int(j)]["start"]) for j in link_jobs}
        unfinished = [j for j in link_jobs if jobs.get(j, {}).get("status") in ("PENDING", "PROCESSING")]
        place_dup = [j for j in link_jobs if jobs.get(j, {}).get("status") == "DONE"
                     and places.get(j, 0) > PLACES_PER_ANALYSIS]
        first_jobs = sorted({str(s["jobId"]) for s in lsubs if s.get("jobId") is not None and s.get("intent") == "first"})
        consumers = sorted({srv for j in first_jobs for kind in ("start", "parked", "reused", "skipped")
                            for srv in events[int(j)][kind]})
        vkey = jobs.get(link_jobs[0], {}).get("video_key") if link_jobs else None
        result_rows = results.get(vkey, 0) if vkey else 0
        per_link.append({
            "phase": phase, "round": rnd, "link": link, "jobs": link_jobs, "reanalyze_jobs": reanalyze,
            "job_starts": starts, "runs": len(lruns), "run_servers": [r["server"] for r in lruns],
            "interrupted_runs": sum(1 for r in lruns if r["interrupted"]), "recovery_reruns": recovery,
            "allowed": allowed, "wrong_duplicates": wrong, "same_job_concurrent": same_job_conc,
            "same_link_concurrent": diff_job_conc, "ai_calls": ai_by_link.get(link, 0),
            "unfinished_jobs": unfinished, "jobs_with_duplicate_places": place_dup,
            "result_rows": result_rows, "result_rows_over_allowed": max(0, result_rows - allowed),
            "consumers": consumers, "split": len(consumers) > 1,
            "statuses": {j: jobs.get(j, {}).get("status") for j in link_jobs},
            "parked": {j: len(events[int(j)]["parked"]) for j in link_jobs},
            "reused": {j: len(events[int(j)]["reused"]) for j in link_jobs},
        })

    phases = defaultdict(lambda: Counter())
    for row in per_link:
        key = row["phase"] if row["round"] is None else f'{row["phase"]} 회차 {row["round"]}'
        c = phases[key]
        c["links"] += 1
        c["jobs"] += len(row["jobs"])
        c["analysis_starts"] += sum(row["job_starts"].values())
        c["runs"] += row["runs"]
        c["ai_calls"] += row["ai_calls"]
        c["allowed"] += row["allowed"]
        c["links_with_wrong_duplicate"] += 1 if row["wrong_duplicates"] else 0
        c["wrong_duplicates"] += row["wrong_duplicates"]
        c["interrupted_runs"] += row["interrupted_runs"]
        c["recovery_reruns"] += row["recovery_reruns"]
        c["same_job_concurrent"] += row["same_job_concurrent"]
        c["same_link_concurrent"] += row["same_link_concurrent"]
        c["unfinished_jobs"] += len(row["unfinished_jobs"])
        c["jobs_with_duplicate_places"] += len(row["jobs_with_duplicate_places"])
        c["result_rows_over_allowed"] += row["result_rows_over_allowed"]
        c["reused_jobs"] += sum(1 for v in row["reused"].values() if v)
        c["parked_events"] += sum(row["parked"].values())
        c["links_split_servers"] += 1 if row["split"] else 0
        c["wrong_duplicates_when_split"] += row["wrong_duplicates"] if row["split"] else 0
        c["wrong_duplicates_when_one_server"] += 0 if row["split"] else row["wrong_duplicates"]
    # 강제 종료마다: 그 서버가 돌리던 작업을 다른 서버가 처음 다룬(분석 시작·재사용·합류·건너뜀) 때까지의 시간,
    # 그 작업이 종료 뒤 다시 분석 프로그램을 돌렸는지(가짜 AI를 다시 불렀는지), 그 작업의 최종 상태.
    takeovers = []
    jobs_status = {j: v.get("status") for j, v in jobs.items()}
    for k in kills:
        for job in k.get("openJobs") or [k.get("victimJob")]:
            if job is None:
                continue
            after = sorted(e for e in timed[int(job)] if e[0] >= k["at"])
            other = [e for e in after if e[1] != k["server"]]
            first = (other or after or [None])[0]
            reran = [r for r in runs if r["job"] == str(job) and r["start"] >= k["at"]]
            takeovers.append({"phase": k.get("phase"), "round": k.get("round"), "killed": k["server"], "job": str(job),
                              "handled_by": first[1] if first else None, "how": first[2] if first else None,
                              "takeover_s": round(first[0] - k["at"], 1) if first else None,
                              "reran_analysis": len(reran),
                              "ai_after_kill": sum(1 for a in ai if a.get("job") == str(job) and a["at"] >= k["at"]),
                              "final_status": jobs_status.get(str(job))})
    servers_used = Counter(r["server"] for r in runs)
    summary = {"phases": {k: dict(v) for k, v in phases.items()}, "runs_by_server": dict(servers_used),
               "ai_calls_unmarked": ai_unmarked, "ai_calls_marked": sum(ai_by_link.values()),
               "kills": kill_log, "takeovers": takeovers, "per_link": per_link}
    (run_dir / "count.json").write_text(json.dumps(summary, ensure_ascii=False, indent=1), encoding="utf-8")
    (run_dir / "count.md").write_text(render(summary), encoding="utf-8")
    return summary


COLS = [("links", "링크"), ("jobs", "작업"), ("analysis_starts", "분석 시작"), ("runs", "분석 실행"), ("ai_calls", "가짜 AI"),
        ("allowed", "허용 실행"), ("wrong_duplicates", "잘못된 중복"), ("links_with_wrong_duplicate", "중복 난 링크"),
        ("interrupted_runs", "끊긴 실행"), ("recovery_reruns", "복구 재실행"), ("same_job_concurrent", "같은 작업 동시"),
        ("same_link_concurrent", "같은 링크 동시"), ("unfinished_jobs", "안 끝난 작업"),
        ("jobs_with_duplicate_places", "장소 중복 저장 작업"), ("result_rows_over_allowed", "결과 행 초과"),
        ("reused_jobs", "결과 재사용 작업"), ("parked_events", "합류"), ("links_split_servers", "나눠 받은 링크"),
        ("wrong_duplicates_when_split", "나눠 받았을 때 중복"), ("wrong_duplicates_when_one_server", "한 서버가 받았을 때 중복")]


def render(s):
    out = ["# 세기 결과(count_dedup.py가 만듦)", "", "## phase별", "",
           "| phase | " + " | ".join(n for _, n in COLS) + " |", "|---" * (len(COLS) + 1) + "|"]
    for k, v in s["phases"].items():
        out.append(f"| {k} | " + " | ".join(str(v.get(c, 0)) for c, _ in COLS) + " |")
    out += ["", f"서버별 분석 실행 {s['runs_by_server']}, 표식 있는 가짜 AI {s['ai_calls_marked']}, 표식 없는 가짜 AI {s['ai_calls_unmarked']}",
            "", "## 강제 종료한 작업의 뒤처리", "", "| 회차 | 종료한 서버 | 작업 | 다룬 서버 | 어떻게 | 종료 뒤 초 | 다시 분석 | 종료 뒤 가짜 AI | 최종 |",
            "|---|---|---|---|---|---|---|---|---|"] + [
            f"| {t['round']} | {t['killed']} | {t['job']} | {t['handled_by']} | {t['how']} | {t['takeover_s']} | {t['reran_analysis']} | "
            f"{t['ai_after_kill']} | {t['final_status']} |" for t in s.get("takeovers", [])] + [
            "", "## 링크별", "", "| phase | 회차 | 링크 끝 | 작업 | 작업별 분석 시작 | 실행(서버) | 가짜 AI | 허용 | 잘못된 중복 | 복구 | 같은 작업 동시 | 결과 행 | 받은 서버 | 상태 |",
            "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in s["per_link"]:
        out.append(f"| {r['phase']} | {r['round'] if r['round'] is not None else ''} | {r['link'][-6:]} | {','.join(r['jobs'])} | "
                   f"{r['job_starts']} | {r['runs']}({','.join(r['run_servers'])}) | {r['ai_calls']} | {r['allowed']} | "
                   f"{r['wrong_duplicates']} | {r['recovery_reruns']} | {r['same_job_concurrent']} | {r['result_rows']} | {','.join(r['consumers'])} | "
                   f"{','.join(f'{j}:{st}' for j, st in r['statuses'].items())} |")
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    summary = count(sys.argv[1])
    for k, v in summary["phases"].items():
        print(k, dict(v))

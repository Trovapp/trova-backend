"""서버 메모리 아끼기 5단계(T67, #613) 복제 측정 한 회차 — 같은 영상 동시 분석, #602 전/후. run_all.sh가 회차마다 부른다(사람 입력 없음).
표준 라이브러리만.

4단계 run_burst.py를 import해서 그대로 쓴다(기동·seed·예열·0.125 CPU 전환·표본·경우 마무리·k6 실행·작업 대기). 바꾼 점:
- --jar before|after: 회차마다 실행할 JAR(compose의 APP_JAR). before = b51fc97a^(33d59ded), after = b51fc97a(#602).
- 프로젝트 trova-memdiet-t67, compose는 3단계 파일 + 이 폴더 compose.override.yml.
- 경우는 a5·dup_same_user·dup_many_users·dup_many_users_late·mixed_a5_flow10(4단계의 a1·a2·a3·a8은 뺐다).
  dup_many_users_late는 같은 회차 dup_many_users가 모두 끝난 뒤 다른 사용자 5명(251~255)이 같은 영상을 동시에 다시 공유한다
  (burst.js SHARE_TAG로 같은 주소). after는 7일 재사용으로 파이썬이 0번이어야 한다.
- 경우마다 DB에서 더 본다: 사용자별 링크 공유 한도 차감(최근 7일, FAILED 아닌 작업 수 — DailyQuotaService와 같은 기준),
  작업별 장소 수, reused_from_job_id(after만 있는 컬럼), video_analysis_results 행 수.
- 앱 로그에서 작업별 "파이프라인 시작"(= 분석 파이썬 실행), "진행 중 — 끝나면 결과를 받는다"(합류), "결과 재사용"을 센다.
사용: python run_reuse.py --jar before --rep 1 --out <절대 경로> --deadline <epoch초>
"""
import argparse
import gzip
import json
import os
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
BURST = HERE.parents[1] / "04-burst" / "reproduce"
HEAVY = HERE.parents[1] / "03-heavy-limits" / "reproduce"
sys.path.insert(0, str(BURST))
import run_burst as rb  # noqa: E402  4단계 도구 재사용(안에서 3단계 run_heavy도 import)

rh = rb.rh
PROJECT = "trova-memdiet-t67"
rb.PROJECT = PROJECT
rh.PROJECT = PROJECT
rb.FILES = ["-f", str(HEAVY / "compose.yml"), "-f", str(HERE / "compose.override.yml")]

# (이름, burst.js SHARE_KIND, 공유 수, 첫 사용자, 사용자 흐름 같이?, 같은 영상을 쓸 앞 경우 이름)
CASES = [("a5", "distinct", 5, 207, False, None),
         ("dup_same_user", "dup_same_user", 5, 221, False, None),
         ("dup_many_users", "dup_many_users", 5, 231, False, None),
         ("dup_many_users_late", "dup_many_users", 5, 251, False, "dup_many_users"),
         ("mixed_a5_flow10", "distinct", 5, 241, True, None)]

log = rb.log
psql = rb.psql


def label_of(rep, name):
    return f"analysis-{rep}-{name}"


def tag_of(label):
    return "t59" + re.sub(r"[^A-Za-z0-9]", "", label)


def db_extra(env, tag, users, job_ids):
    ids = ",".join(str(int(i)) for i in job_ids) or "0"
    quota = psql(env, "select user_id,count(*) from processing_jobs where user_id in (" + ",".join(str(u) for u in users) + ")"
                      " and created_at >= now() - interval '7 days' and status <> 'FAILED' group by user_id order by user_id")
    places = psql(env, f"select processing_job_id,count(*) from saved_places where processing_job_id in ({ids}) group by 1 order by 1")
    reused = psql(env, f"select id,coalesce(reused_from_job_id::text,'-') from processing_jobs where id in ({ids}) order by id")
    results = psql(env, "select count(*) from video_analysis_results")
    return {"quota_used_by_user": {r[0]: int(r[1]) for r in quota if len(r) == 2},
            "places_by_job": {r[0]: int(r[1]) for r in places if len(r) == 2},
            "reused_from_by_job": {r[0]: r[1] for r in reused if len(r) == 2} if reused else None,
            "video_analysis_results_rows": int(results[0][0]) if results and results[0] and results[0][0].isdigit() else None}


def run_cases(env, out, a, meta, sampler, procs):
    # 1 CPU 동안 분석 1개를 끝까지 한 번(4단계와 같은 예열, 판정에 안 씀)
    sampler.stage = procs.stage = "warmup-share"
    p = rb.k6(env, "warmshare", "/burst/burst.js", {"MODE": "share", "SHARE_KIND": "distinct", "USERS": 1, "SHARE_USER0": 200}, 150)
    (out / "k6-warmshare.log").write_text(rb.k6_wait(p))
    meta["warmup_share"] = rb.wait_jobs(env, "t59warmshare", 300, None)
    cases = []
    rb.go_idle(env, out, meta, sampler, procs)
    for name, kind, k, user0, with_flow, same_as in CASES:
        if time.time() + rb.WAIT_CAP + 200 > a.deadline:
            meta["stopped"] = f"시간 상한으로 {name} 전에 멈춤"
            break
        label = label_of(a.rep, name)
        share_label = label_of(a.rep, same_as) if same_as else label
        tag = tag_of(share_label)
        users = list(range(user0, user0 + (1 if kind == "dup_same_user" else k)))
        sampler.stage = procs.stage = label
        log(f"경우 {label}: {kind} {k}개, 사용자 {users[0]}~{users[-1]}{', 영상 = ' + same_as if same_as else ''}"
            f"{' + 사용자 흐름 10명' if with_flow else ''}")
        t0 = time.time()
        extra = {"MODE": "share", "SHARE_KIND": kind, "USERS": k, "SHARE_USER0": user0}
        if same_as:
            extra["SHARE_TAG"] = share_label
        ps = rb.k6(env, label, "/burst/burst.js", extra, 180)
        pf = None
        if with_flow:
            pf = rb.k6(env, label + "-flow", "/scripts/flow.js", {"USERS": rb.MIXED_FLOW_USERS, "DURATION": f"{rb.MIXED_FLOW_SECONDS}s",
                                                                 "OFFSET": rb.MIXED_FLOW_OFFSET, "HEAVY": 1}, rb.MIXED_FLOW_SECONDS + 240)
        (out / f"k6-{label}.log").write_text(rb.k6_wait(ps))
        waited, status, capped = rb.wait_jobs(env, tag, rb.WAIT_CAP, None)
        if pf:
            (out / f"k6-{label}-flow.log").write_text(rb.k6_wait(pf))
        t1 = time.time()
        jobs = [j for j in rb.job_rows(env, tag) if j.get("user_id", "").isdigit() and int(j["user_id"]) in users]
        job_status = {}
        for j in jobs:
            job_status[j["status"]] = job_status.get(j["status"], 0) + 1
        row = {"case": name, "kind": kind, "shares": k, "users": [users[0], users[-1]], "same_video_as": same_as, "with_flow": with_flow,
               "t0": t0, "t1": t1, "wait_all_done_s": round(waited, 1), "job_status_tag_all": status, "job_status": job_status,
               "wait_capped": capped, "share": rb.k6_burst_values(out / f"k6-{label}.json"), "jobs": jobs,
               "db": db_extra(env, tag, users, [j["id"] for j in jobs]), "prom": rh.prom_stage(t0, t1), **rb.stage_samples(out, label)}
        if pf:
            row["flow"] = rh.k6_values(out / f"k6-{label}-flow.json")
        rb.finish_case(env, row, meta, cases, out)
        if meta.get("stopped"):
            break
        sampler.stage = procs.stage = f"cooldown-{name}"
        time.sleep(rb.COOLDOWN)
    return cases


START_ANY = re.compile(r"ProcessingJob (\d+) 파이프라인 시작\(([^,]+), ([^)]*)\)")
PARKED = re.compile(r"ProcessingJob (\d+) 같은 영상 분석\(작업 (\d+)\) 진행 중")
REUSED = re.compile(r"ProcessingJob (\d+) 같은 영상 분석 결과 재사용\(원본 작업 (\d+)\)")


def log_jobs(out):
    """작업별 분석 시작(= 파이썬 실행)·합류·재사용. 4단계 log_job_waits의 집계도 같이 남긴다."""
    base = rb.log_job_waits(out)
    path = out / "app-log-masked.txt.gz"
    if not path.exists():
        return base
    text = gzip.open(path, "rt", encoding="utf-8").read()
    starts = {}
    for m in START_ANY.finditer(text):
        starts.setdefault(m.group(1), []).append(m.group(3)[:60])
    base["pipeline_starts"] = starts
    base["parked"] = [[m.group(1), m.group(2)] for m in PARKED.finditer(text)]
    base["reused"] = [[m.group(1), m.group(2)] for m in REUSED.finditer(text)]
    return base


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True, choices=["before", "after"])
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR=a.jar, BURST_DIR=str(HERE), SEED4_DIR=str(BURST))
    jar_info = Path(os.environ["JAR_DIR"]) / f"{a.jar}.txt"
    meta = {"group": "analysis-reuse", "jar": a.jar, "rep": a.rep, "started": time.time(),
            "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "app_memory": os.environ.get("APP_MEMORY"), "thp_mode": os.environ.get("THP_MODE", "off"),
            "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip(), "cooldown_s": rb.COOLDOWN, "wait_cap_s": rb.WAIT_CAP}
    sampler = rh.StatsSampler(env, out / "docker-stats.jsonl")
    procs = rb.ProcSampler(env, out / "procs.jsonl")
    cases = []
    try:
        log(f"회차 {a.rep}({a.jar}): 깨끗이 내림 (상한 {meta['app_memory']}, THP {meta['thp_mode']}, 설정 '{meta['app_extra_env']}')")
        rb.boot_and_warm(env, out, meta, sampler, procs, "analysis")
        cases = run_cases(env, out, a, meta, sampler, procs)
        if rh.app_state(env).get("Running"):
            rh.snapshot(env, out, "99-after")
    except Exception as e:  # 실패도 기록하고 내린다. 앱 종료는 측정 결과(stopped)이지 도구 오류가 아니다.
        meta["error"] = f"{type(e).__name__}: {e}"
        log("오류:", meta["error"])
    finally:
        sampler.stop_flag.set()
        procs.stop_flag.set()
        meta["final_state"] = rh.app_state(env)
        try:
            meta["log_counts"] = rh.save_logs(env, out)
            meta["fake_external_calls"] = rh.get_json(rh.MOCK + "/__stats")
        except Exception as e:
            meta["collect_error"] = type(e).__name__
        meta["log_jobs"] = log_jobs(out)
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str))
        rb.dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.rep}({a.jar}) 끝: 경우 {len(cases)}개, {meta.get('stopped', '모두 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

"""서버 메모리 아끼기 10단계(T88) 복제 측정 한 회차 — 메모리 개선 전/후가 같은 조건에서 동시 사용자 몇 명까지 버티나.
run_all.sh가 회차마다 부른다(사람 입력 없음). 표준 라이브러리만.

4단계 run_burst.py(기동·seed·예열·0.125 CPU 전환·표본·k6 실행·작업 대기)와 6단계 run_click.py(호스트 남은 메모리·입장 제한 지표)를
import해서 그대로 쓴다. 이 파일이 새로 정하는 것(측정 전에 고정, README "시나리오"와 같다):
- 단계: 사용자 10 → 20 → 30 → 50 → 75 → 100명, 단계당 사용자 흐름 180초, 단계 사이 쉼 20초.
- 사용자 흐름: 이 폴더 flow.js(1단계 복사본) HEAVY=1, SHARE_RATIO=0(흐름 안 공유는 끔), 사용자 1..N.
- 영상 분석: 단계 시작 1초 뒤 burst.js share distinct로 min(N // 10, 5)개를 같은 순간에(사용자 201..). 흐름이 끝나면
  그 단계 작업이 모두 끝날 때까지 최대 JOB_WAIT_CAP초 기다린다(이 대기는 단계 안, 쉼 20초는 그 뒤).
- 버틴다 기준(단계마다, 하나라도 어기면 그 단계 실패 → 그 회차 멈춤):
  1. 앱 종료·OOM 0(컨테이너 Running, OOMKilled 아님, cgroup memory.events oom_kill 증가 0)
  2. 5xx 0 — 흐름 요청·SSE·공유 요청의 500~599 중 503 뺀 것(503은 정상 거절로 따로 센다)
  3. 응답 없음 1% 미만 — 흐름·공유 요청 중 k6 시간 초과(상태 0). 시간 초과는 1단계 flow.js 그대로 30초(사진만 앱과 같은 10초).
     SSE는 일부러 오래 여는 연결이라 응답 없음 분모·분자에서 뺀다.
  4. 분석 작업 실패 0 — 그 단계 작업 중 FAILED, 또는 대기 상한 안에 끝나지 않은 작업.
- --jar before|after와 --extra-env(JVM 설정 env 파일)는 run_all.sh가 준다(전 c1·후 c5).
--check: 기동·seed·짧은 예열(30초씩)·흐름 10명 30초·분석 1개만 하고 내린다(두 커밋이 같은 seed·하네스로 뜨는지 확인용, 판정 안 함).
사용: python run_capacity.py --jar before --extra-env <env 파일> --rep 1 --out <절대 경로> --deadline <epoch초> [--check]
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BURST = HERE.parents[1] / "04-burst" / "reproduce"
HEAVY = HERE.parents[1] / "03-heavy-limits" / "reproduce"
CLICK = HERE.parents[1] / "06-home-trip-burst" / "reproduce"
sys.path.insert(0, str(BURST))
sys.path.insert(0, str(CLICK))
import run_burst as rb  # noqa: E402  4단계 도구(안에서 3단계 run_heavy도 import)
import run_click as rc  # noqa: E402  6단계 도구(import 때 프로젝트를 t69로 바꾸므로 아래에서 다시 덮는다)

rh = rb.rh
PROJECT = "trova-memdiet-t88"
rb.PROJECT = PROJECT
rh.PROJECT = PROJECT
rb.FILES = ["-f", str(HEAVY / "compose.yml"), "-f", str(HERE / "compose.override.yml")]

USERS = [10, 20, 30, 50, 75, 100]
STAGE_SECONDS = 180
COOLDOWN = 20
JOB_WAIT_CAP = 300
SHARE_USER0 = 201
TIMEOUT_LIMIT = 0.01
APP_MEMORY_MIB = 764
log = rb.log


def host_avail_mb():
    """호스트 남은 메모리(MB). 윈도우는 6단계 run_click(typeperf) 그대로, 맥은 vm_stat의 free+inactive+speculative 페이지 × 페이지 크기
    (run_all.sh host_avail_mb와 같은 정의). 읽지 못하면 None."""
    if sys.platform != "darwin":
        return rc.host_avail_mb()
    try:
        r = subprocess.run(["vm_stat"], capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    size = re.search(r"page size of (\d+) bytes", r.stdout or "")
    if not size:
        return None
    pages = 0
    for key in ("Pages free", "Pages inactive", "Pages speculative"):
        m = re.search(rf"^{key}:\s+(\d+)", r.stdout, re.M)
        if not m:
            return None
        pages += int(m.group(1))
    return round(pages * int(size.group(1)) / 1048576)


# G1은 Young·Full 말고 Remark·Cleanup 멈춤도 있다. 모두 센다(SerialGC는 Young·Full뿐).
GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\]\[gc\s*\] GC\(\d+\) Pause (Young|Full|Remark|Cleanup)[^\n]* ([\d.]+)ms$", re.M)


def gc_pauses(out, t0, t1):
    """gc.log(돌려 쓴 파일 포함)에서 [t0, t1] 안에 끝난 멈춤. 줄 시각은 멈춤이 끝난 때다(6단계 run_click.gc_pauses + G1 종류)."""
    pauses = []
    for path in sorted(out.glob("gc.log*")):
        if path.suffix == ".gz":
            continue
        for m in GC_LINE.finditer(path.read_text(encoding="utf-8", errors="replace")):
            try:
                end = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()
            except ValueError:
                continue
            if t0 <= end <= t1:
                pauses.append((m.group(2), float(m.group(3)) / 1000))
    full = [s for kind, s in pauses if kind == "Full"]
    return {"count": len(pauses), "full_count": len(full), "max_s": round(max((s for _, s in pauses), default=0), 3),
            "total_s": round(sum(s for _, s in pauses), 3), "full_max_s": round(max(full, default=0), 3)}


def jobs(env, tag):
    """그 단계 작업(source_url에 tag)의 상태별 수와 실패 문구. 전·후 모두 있는 열만 쓴다."""
    rows = rb.psql(env, "select id,status,round(extract(epoch from (updated_at-created_at))::numeric,1),left(coalesce(error_message,''),120)"
                        f" from processing_jobs where source_url like '%{tag}%' order by id")
    out = [{"id": r[0], "status": r[1], "secs": r[2], "error": r[3] if len(r) > 3 else ""} for r in rows if len(r) >= 3]
    return out


def judge(row):
    """버틴다 기준(모듈 설명 1~4). 어긴 것 목록을 돌려준다(비면 통과)."""
    fails = []
    f, s = row["flow"], row["share"]
    if not row["app_running"] or row["oom_killed"] or (row.get("oom_kill_delta") or 0) > 0:
        fails.append(f"앱 종료·OOM(running={row['app_running']}, OOMKilled={row['oom_killed']}, oom_kill+{row.get('oom_kill_delta')})")
    c5xx = (f.get("c5xx") or 0) + (f.get("sse_bad", {}).get("c5xx") or 0) + (s.get("c5xx") or 0)
    if c5xx:
        fails.append(f"5xx {c5xx}건")
    reqs = (f.get("requests") or 0) + (s.get("requests") or 0)
    tmo = (f.get("timeout") or 0) + (s.get("timeout") or 0)
    if not reqs:
        fails.append("요청 0건(k6 결과 없음)")
    elif tmo / reqs >= TIMEOUT_LIMIT:
        fails.append(f"응답 없음 {tmo}/{reqs}건({tmo / reqs:.1%})")
    bad_jobs = [j for j in row["jobs"] if j["status"] == "FAILED"]
    if bad_jobs:
        fails.append(f"분석 작업 실패 {len(bad_jobs)}건")
    if row["job_wait_capped"]:
        left = [j for j in row["jobs"] if j["status"] in ("PENDING", "PROCESSING")]
        fails.append(f"분석 작업 {len(left)}건이 {JOB_WAIT_CAP}초 대기 안에 안 끝남")
    if f.get("missing"):
        fails.append("흐름 k6 결과 파일 없음")
    return fails


def run_stage(env, out, a, meta, sampler, procs, n, cases):
    label = f"cap-{a.rep}-u{n}"
    share_label = f"cap-{a.rep}-u{n}-share"
    tag = "t59" + re.sub(r"[^A-Za-z0-9]", "", share_label)
    k = min(n // 10, 5)
    sampler.stage = procs.stage = label
    before_events = rb.cgroup_events(env)
    log(f"단계 {label}: 사용자 흐름 {n}명 {STAGE_SECONDS}초 + 영상 분석 {k}개 동시")
    t0 = time.time()
    pf = rb.k6(env, label, "/flow10/flow.js", {"USERS": n, "DURATION": f"{STAGE_SECONDS}s", "OFFSET": 0, "HEAVY": 1,
                                                "SHARE_RATIO": 0}, STAGE_SECONDS + 240)
    ps = rb.k6(env, share_label, "/burst/burst.js", {"MODE": "share", "SHARE_KIND": "distinct", "USERS": k,
                                                       "SHARE_USER0": SHARE_USER0}, 180)
    (out / f"k6-{share_label}.log").write_text(rb.k6_wait(ps), encoding="utf-8")
    (out / f"k6-{label}.log").write_text(rb.k6_wait(pf), encoding="utf-8")
    t_flow = time.time()
    waited, status, capped = rb.wait_jobs(env, tag, JOB_WAIT_CAP, None)
    t1 = time.time()
    share = rb.k6_burst_values(out / f"k6-{share_label}.json")
    row = {"users": n, "analyses": k, "t0": t0, "t_flow_end": t_flow, "t1": t1, "job_wait_s": round(waited, 1),
           "job_status": status, "job_wait_capped": capped, "jobs": jobs(env, tag),
           "flow": rh.k6_values(out / f"k6-{label}.json"),
           "share": {kk: share.get(kk) for kk in ["requests", "ok", "c4xx", "c429", "c503", "c5xx", "timeout", "p95_ms", "share_status"]},
           "prom": rh.prom_stage(t0, t1), "prom_extra": rc.prom_extra(t0, t1), "gc_log": gc_pauses(out, t0, t1),
           "host_avail_mb": host_avail_mb(), **rb.stage_samples(out, label)}
    row["cgroup_remaining_min_mib"] = round(APP_MEMORY_MIB - row["container_mem_max_mib"], 1) if row["container_mem_max_mib"] else None
    state = rh.app_state(env)
    row["app_running"] = bool(state.get("Running"))
    row["oom_killed"] = bool(state.get("OOMKilled"))
    row["exit_code"] = state.get("ExitCode")
    if row["app_running"]:
        row["cgroup"] = rb.cgroup_events(env)
        row["oom_kill_delta"] = row["cgroup"].get("oom_kill", 0) - before_events.get("oom_kill", 0)
    row["fails"] = judge(row)
    row["passed"] = not row["fails"]
    cases.append(row)
    (out / "cases.json").write_text(json.dumps(cases, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
    f = row["flow"]
    log(f"  {n}명: 흐름 요청 {f.get('requests')} 성공 {f.get('ok')} 503 {f.get('c503')} 5xx {f.get('c5xx')} 응답없음 {f.get('timeout')}"
        f" p95 {f.get('p95_ms')}ms | 공유 {row['share'].get('share_status')} 작업 {status} {waited:.0f}초"
        f" | 컨테이너 최대 {row['container_mem_max_mib']:.0f}MiB, GC 최대 {row['gc_log']['max_s']}초·Full {row['gc_log']['full_count']}번"
        f" | 호스트 남은 메모리 {row['host_avail_mb']}MB → {'통과' if row['passed'] else '실패: ' + '; '.join(row['fails'])}")
    return row


def run_stages(env, out, a, meta, sampler, procs):
    cases = []
    rb.go_idle(env, out, meta, sampler, procs)
    meta["host_avail_mb_idle"] = host_avail_mb()
    for n in USERS:
        if time.time() + STAGE_SECONDS + JOB_WAIT_CAP + 120 > a.deadline:
            meta["stopped"] = f"시간 상한으로 {n}명 전에 멈춤(판정 아님)"
            meta["deadline_hit"] = True
            break
        row = run_stage(env, out, a, meta, sampler, procs, n, cases)
        if not row["passed"]:
            meta["stopped"] = f"{n}명에서 기준 실패: {'; '.join(row['fails'])}"
            break
        sampler.stage = procs.stage = f"cooldown-u{n}"
        time.sleep(COOLDOWN)
    passed = [c["users"] for c in cases if c["passed"]]
    meta["max_users_passed"] = max(passed) if passed else 0
    meta["first_fail"] = next(({"users": c["users"], "fails": c["fails"]} for c in cases if not c["passed"]), None)
    return cases


def run_check(env, out, a, meta, sampler, procs):
    """기동·seed·짧은 예열만 한 뒤 흐름 10명 30초와 분석 1개(1 CPU 그대로). 두 커밋이 같은 하네스로 뜨는지 본다."""
    label, share_label = f"check-{a.rep}-u10", f"check-{a.rep}-share"
    tag = "t59" + re.sub(r"[^A-Za-z0-9]", "", share_label)
    pf = rb.k6(env, label, "/flow10/flow.js", {"USERS": 10, "DURATION": "30s", "OFFSET": 0, "HEAVY": 1, "SHARE_RATIO": 0,
                                                "RAMP_S": 5}, 300)
    ps = rb.k6(env, share_label, "/burst/burst.js", {"MODE": "share", "SHARE_KIND": "distinct", "USERS": 1,
                                                       "SHARE_USER0": SHARE_USER0}, 180)
    (out / f"k6-{share_label}.log").write_text(rb.k6_wait(ps), encoding="utf-8")
    (out / f"k6-{label}.log").write_text(rb.k6_wait(pf), encoding="utf-8")
    waited, status, capped = rb.wait_jobs(env, tag, 180, None)
    f = rh.k6_values(out / f"k6-{label}.json")
    meta["check"] = {"flow": {kk: f.get(kk) for kk in ["requests", "ok", "c4xx", "c429", "c503", "c5xx", "timeout", "p95_ms", "sse_held"]},
                     "flow_by_step": {s: v for s, v in (f.get("by_step") or {}).items() if v.get("count")},
                     "share": rb.k6_burst_values(out / f"k6-{share_label}.json").get("share_status"),
                     "jobs": jobs(env, tag), "job_wait_s": round(waited, 1), "job_wait_capped": capped}
    log("확인:", json.dumps(meta["check"], ensure_ascii=False, default=str))
    return []


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True, choices=["before", "after"])
    ap.add_argument("--extra-env", required=True)
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    ap.add_argument("--check", action="store_true")
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    if a.check:
        rh.WARMUP_SECONDS = 30
        rh.HEAVY_WARMUP_SECONDS = 30
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR=a.jar, APP_EXTRA_ENV=a.extra_env)
    jar_info = Path(os.environ["JAR_DIR"]) / f"{a.jar}.txt"
    meta = {"group": "capacity-check" if a.check else "capacity", "jar": a.jar, "rep": a.rep, "started": time.time(),
            "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "app_memory": os.environ.get("APP_MEMORY"), "thp_mode": os.environ.get("THP_MODE", "off"),
            "app_extra_env": Path(a.extra_env).read_text().strip(), "users": USERS, "stage_s": STAGE_SECONDS,
            "cooldown_s": COOLDOWN, "job_wait_cap_s": JOB_WAIT_CAP, "timeout_limit": TIMEOUT_LIMIT,
            "host_avail_mb_start": host_avail_mb()}
    sampler = rh.StatsSampler(env, out / "docker-stats.jsonl")
    procs = rb.ProcSampler(env, out / "procs.jsonl")
    cases = []
    try:
        log(f"회차 {a.rep}({a.jar}): 깨끗이 내림 (상한 {meta['app_memory']}, THP {meta['thp_mode']}, 설정 '{meta['app_extra_env']}')")
        rb.boot_and_warm(env, out, meta, sampler, procs, "cap")
        cases = (run_check if a.check else run_stages)(env, out, a, meta, sampler, procs)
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
        meta["host_avail_mb_end"] = host_avail_mb()
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
        rb.dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.rep}({a.jar}) 끝: 단계 {len(cases)}개, 버틴 최대 {meta.get('max_users_passed')}명,"
            f" {meta.get('stopped', '모두 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

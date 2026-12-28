"""서버 메모리 아끼기 6단계(T69) 복제 측정 한 회차 — 홈·같은 여행 몰림(10·25·50·100명), 전/후. run_all.sh가 회차마다 부른다(사람 입력 없음).
표준 라이브러리만.

4단계 run_burst.py를 import해서 그대로 쓴다(기동·seed·예열·0.125 CPU 전환·표본·경우 마무리·k6 실행·회복 계산). 바꾼 점:
- --jar before|after: 회차마다 실행할 JAR(compose의 APP_JAR).
- 프로젝트 trova-memdiet-t69, compose는 3단계 파일 + 이 폴더 compose.override.yml. burst.js·seed_burst.sql은 4단계 것 그대로.
- 경우는 home·trip만. 4단계와 달리 50% 넘게 무너져도 100명까지 모두 잰다(전/후 100명 숫자가 이 단계의 목적).
- 사진 캐시 채우기(4단계 click 앞부분)는 하지 않는다(사진 경우가 없음).
- 경우마다 더 남기는 것:
  - GC 멈춤: Prometheus 최대값은 앞 경우 값이 이어 보이므로, gc.log에서 그 경우 시간 안에 끝난 멈춤만 골라 최대·합·Full 횟수를 센다.
  - Prometheus: URI별 요청 수·처리 시간 합·SQL 수 합(trova_db_queries_per_request), 서버 쪽 상태별 수(클라이언트가 먼저 끊은 뒤
    서버가 낸 500도 보이게), Hikari 대기·시간 초과, 스레드 상태별 최대, 입장 제한 지표(trova_admission_*, 있으면).
  - 호스트(윈도우) 남은 메모리 MB(typeperf, 경우 끝마다).
사용: python run_click.py --jar before --rep 1 --out <절대 경로> --deadline <epoch초>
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
sys.path.insert(0, str(BURST))
import run_burst as rb  # noqa: E402  4단계 도구 재사용(안에서 3단계 run_heavy도 import)

rh = rb.rh
PROJECT = "trova-memdiet-t69"
rb.PROJECT = PROJECT
rh.PROJECT = PROJECT
rb.FILES = ["-f", str(HEAVY / "compose.yml"), "-f", str(HERE / "compose.override.yml")]

CASES = ["home", "trip"]
USERS = [10, 25, 50, 100]
log = rb.log

GC_LINE = re.compile(r"^\[([^\]]+)\]\[[^\]]+\]\[info\]\[gc\s*\] GC\(\d+\) Pause (Young|Full)[^\n]* ([\d.]+)ms$", re.M)


def host_avail_mb():
    """윈도우 호스트 남은 메모리(MB). typeperf가 없으면(다른 OS) None. PC 이름이 든 머리줄은 남기지 않는다."""
    try:
        r = subprocess.run(["typeperf", r"\Memory\Available MBytes", "-sc", "1"], capture_output=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    # 한국어 윈도우 출력은 UTF-8이 아니라 text=True로 읽다 실패했다(queue-100 회차). 숫자만 필요하므로 깨지는 글자는 바꿔 읽는다.
    for line in (r.stdout or b"").decode("utf-8", errors="replace").splitlines():  # 머리줄의 둘째 칸은 숫자가 아니라 건너뛴다
        parts = line.replace('"', "").split(",")
        if len(parts) == 2:
            try:
                return round(float(parts[1]))
            except ValueError:
                pass
    return None


def gc_pauses(out, t0, t1):
    """gc.log(돌려 쓴 파일 포함)에서 [t0, t1] 안에 끝난 멈춤. 줄 시각은 멈춤이 끝난 때다."""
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


def prom_extra(t0, t1):
    w = f"{max(15, int(t1 - t0))}s"
    q = {
        "requests_by_uri": f"sum by (uri)(increase(http_server_requests_seconds_count{{uri!~'/actuator.*'}}[{w}])) > 0",
        "seconds_sum_by_uri": f"sum by (uri)(increase(http_server_requests_seconds_sum{{uri!~'/actuator.*'}}[{w}])) > 0",
        "status_count": f"sum by (status)(increase(http_server_requests_seconds_count{{uri!~'/actuator.*'}}[{w}])) > 0",
        "sql_sum_by_uri": f"sum by (uri)(increase(trova_db_queries_per_request_sum[{w}])) > 0",
        "sql_count_by_uri": f"sum by (uri)(increase(trova_db_queries_per_request_count[{w}])) > 0",
        "hikari_active_max": f"max(max_over_time(hikaricp_connections_active[{w}]))",
        "thread_states_max": f"max by (state)(max_over_time(jvm_threads_states_threads[{w}]))",
        "admission_rejected": f"sum by (reason)(increase(trova_admission_rejected_total[{w}]))",
        "admission_active_max": f"max(max_over_time(trova_admission_active[{w}]))",
        "admission_waiting_max": f"max(max_over_time(trova_admission_waiting[{w}]))",
    }
    result = {k: rh.prom(v, t1) for k, v in q.items()}
    # 거절 사유별 정확한 수: increase()는 5초 표본 사이에서 빠지는 경우가 있어(queue-100 회차) 누적값을 경우 앞뒤로 읽어 뺀다.
    cum = "sum by (reason)(trova_admission_rejected_total)"
    result["admission_rejected_cum_t0"] = rh.prom(cum, t0)
    result["admission_rejected_cum_t1"] = rh.prom(cum, t1)
    return result


def run_cases(env, out, a, meta, sampler, procs):
    cases = []
    rb.go_idle(env, out, meta, sampler, procs)
    meta["host_avail_mb_idle"] = host_avail_mb()
    for case in CASES:
        for n in USERS:
            if time.time() + rb.PROBE_S + 200 > a.deadline:
                meta["stopped"] = f"시간 상한으로 {case}-{n} 전에 멈춤"
                return cases
            label = f"click-{a.rep}-{case}-u{n}"
            sampler.stage = procs.stage = label
            extra = {"MODE": "click", "CASE": case, "USERS": n, "TRIP_ID": 1, "EDIT_PLACE_ID": 1,
                     "PRE_S": rb.PRE_S, "PROBE_S": rb.PROBE_S, "PROBE_USER": 300, "PLACE_ID": rb.WARM_PLACE}
            log(f"경우 {label} 시작")
            t0 = time.time()
            p = rb.k6(env, label, "/burst/burst.js", extra, rb.PROBE_S + 180)
            (out / f"k6-{label}.log").write_text(rb.k6_wait(p), encoding="utf-8")
            t1 = time.time()
            burst = rb.k6_burst_values(out / f"k6-{label}.json")
            row = {"case": case, "users": n, "t0": t0, "t1": t1, "burst": burst, "recovery": rb.recovery(burst.get("probe_windows", [])),
                   "prom": rh.prom_stage(t0, t1), "prom_extra": prom_extra(t0, t1), "gc_log": gc_pauses(out, t0, t1),
                   "host_avail_mb": host_avail_mb(), **rb.stage_samples(out, label)}
            rb.finish_case(env, row, meta, cases, out)
            log(f"  GC(로그) 최대 {row['gc_log']['max_s']}초·합 {row['gc_log']['total_s']}초·Full {row['gc_log']['full_count']}번,"
                f" 호스트 남은 메모리 {row['host_avail_mb']}MB")
            if meta.get("stopped"):
                return cases
            sampler.stage = procs.stage = f"cooldown-{case}-u{n}"
            time.sleep(rb.COOLDOWN)
    return cases


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True, choices=["before", "after"])
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR=a.jar, BURST_DIR=str(BURST), SEED4_DIR=str(BURST))
    jar_info = Path(os.environ["JAR_DIR"]) / f"{a.jar}.txt"
    meta = {"group": "home-trip-burst", "jar": a.jar, "rep": a.rep, "started": time.time(),
            "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "app_memory": os.environ.get("APP_MEMORY"), "thp_mode": os.environ.get("THP_MODE", "off"),
            "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip(), "cooldown_s": rb.COOLDOWN,
            "host_avail_mb_start": host_avail_mb()}
    sampler = rh.StatsSampler(env, out / "docker-stats.jsonl")
    procs = rb.ProcSampler(env, out / "procs.jsonl")
    cases = []
    try:
        log(f"회차 {a.rep}({a.jar}): 깨끗이 내림 (상한 {meta['app_memory']}, THP {meta['thp_mode']}, 설정 '{meta['app_extra_env']}')")
        rb.boot_and_warm(env, out, meta, sampler, procs, "click")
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
        except Exception as e:
            meta["collect_error"] = type(e).__name__
        meta["host_avail_mb_end"] = host_avail_mb()
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
        rb.dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.rep}({a.jar}) 끝: 경우 {len(cases)}개, {meta.get('stopped', '모두 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

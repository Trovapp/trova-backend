"""서버 메모리 아끼기 4단계(T59, #599) 복제 측정 한 회차. run_all.sh가 (묶음, 회차)마다 부른다(사람 입력 없음). 표준 라이브러리만.

3단계 run_heavy.py의 도구(스냅숏·docker stats 표본·Prometheus 단계 집계·로그 가리기·health 대기)를 import해서 그대로 쓴다.
compose는 3단계 파일 + 이 폴더 compose.override.yml, 프로젝트 trova-memdiet-t59. JAR는 run_all.sh가 만든 main.jar 하나, JVM 설정은 c5.

묶음(--group):
- analysis: 동시 영상 분석. 서로 다른 영상 1·2·3·5·8개를 같은 순간에 공유 → 모두 끝날 때까지(최대 WAIT_CAP초) 기다림.
            같은 영상 동시 공유 두 가지(한 사용자 5번 / 사용자 5명), 분석 5개 + 사용자 흐름 10명(flow.js 120초) 혼합.
- click:    동시 클릭(몰림). home·trip·photo_cold·photo_warm·coedit 각각 10·25·50·100명이 같은 순간에. 몰림 10초 전부터
            115초 동안 다른 사용자 한 명이 1초마다 조회해 회복을 본다(burst.js probe).
한 회차 순서: 깨끗이 내림 → 기동(1 CPU) → seed(3단계 seed.sql + seed_burst.sql) → 예열 150초(5명, 무거운 일 없음)
→ 사진 경로 예열 90초(3명) → [analysis: 분석 1개를 1 CPU에서 끝까지] [click: 장소 11 사진 캐시 채우기] → 0.125 CPU → 60초 쉼 → 스냅숏
→ 경우들(경우 사이 20초 쉼) → 스냅숏 → 로그 저장 → 내림.
멈춤: 앱이 죽으면 그 회차의 남은 경우를 건너뛴다. click의 home·trip·coedit은 (5xx+응답 없음) 50% 이상이면 그 경우의 더 큰 N을 건너뛴다
(사진은 0.125 CPU에서 거의 다 10초 시간 초과라 앱이 살아 있는 한 끝까지 잰다).
사용: python3 run_burst.py --group analysis --rep 1 --out <절대 경로> --deadline <epoch초>
"""
import argparse
import gzip
import json
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
HEAVY = HERE.parents[1] / "03-heavy-limits" / "reproduce"
sys.path.insert(0, str(HEAVY))
import run_heavy as rh  # noqa: E402  3단계 도구 재사용

PROJECT = "trova-memdiet-t59"
FILES = ["-f", str(HEAVY / "compose.yml"), "-f", str(HERE / "compose.override.yml")]
COOLDOWN = 20
IDLE = 60
WAIT_CAP = 600
POLL = 5
CLICK_USERS = [10, 25, 50, 100]
CLICK_CASES = ["home", "trip", "photo_cold", "photo_warm", "coedit"]
COLD_PLACE = {10: 7, 25: 8, 50: 9, 100: 10}
WARM_PLACE = 11
CLICK_BREAK = 0.5
PROBE_S = 115  # 몰림 10초 + 가장 긴 몰림(최대 약 75초) + 회복 30초
PRE_S = 10
# 분석 경우: (이름, burst.js SHARE_KIND, 공유 수, 첫 사용자, 사용자 흐름 같이?)
ANALYSIS_CASES = [("a1", "distinct", 1, 201, False), ("a2", "distinct", 2, 202, False), ("a3", "distinct", 3, 204, False),
                  ("a5", "distinct", 5, 207, False), ("a8", "distinct", 8, 212, False),
                  ("dup_same_user", "dup_same_user", 5, 221, False), ("dup_many_users", "dup_many_users", 5, 231, False),
                  ("mixed_a5_flow10", "distinct", 5, 241, True)]
MIXED_FLOW_USERS = 10
MIXED_FLOW_SECONDS = 120
MIXED_FLOW_OFFSET = 120  # flow.js 사용자 121~130(공유 사용자와 겹치지 않게)


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def dc(*args, env=None, check=True, timeout=900):
    r = subprocess.run(["docker", "compose", *FILES, "-p", PROJECT, *args], env=env, capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"실패: {' '.join(args[:3])} rc={r.returncode} {(r.stderr or '')[-800:]}")
    return r


rh.dc = dc
rh.PROJECT = PROJECT


def psql(env, sql, timeout=120):
    r = dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-At", "-F", "\t", "-c", sql, env=env, check=False, timeout=timeout)
    return [line.split("\t") for line in (r.stdout or "").splitlines() if line.strip()]


def k6(env, label, script, extra, limit):
    args = ["docker", "compose", *FILES, "-p", PROJECT, "--profile", "load", "run", "--rm", "-e", f"LABEL={label}"]
    for k, v in extra.items():
        args += ["-e", f"{k}={v}"]
    p = subprocess.Popen(args + ["k6", "run", "--quiet", script], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    p.limit = limit
    return p


def k6_wait(p):
    try:
        return p.communicate(timeout=p.limit)[0]
    except subprocess.TimeoutExpired:
        p.kill()
        return (p.communicate()[0] or "") + f"\n[run_burst] k6가 {p.limit}초 안에 끝나지 않아 멈춤"


class ProcSampler(threading.Thread):
    """docker top(데몬 쪽, 앱 CPU를 쓰지 않음)으로 5초마다 java·python 프로세스 수와 RSS를 남긴다."""

    def __init__(self, env, path):
        super().__init__(daemon=True)
        self.env, self.path, self.stop_flag = env, path, threading.Event()
        self.stage = "boot"

    def run(self):
        cid = rh.app_id(self.env)
        with self.path.open("a") as f:
            while not self.stop_flag.is_set():
                r = rh.docker("top", cid, "-eo", "pid,rss,comm", timeout=30)
                if r.returncode == 0:
                    java, py = [], []
                    for line in r.stdout.splitlines()[1:]:
                        parts = line.split()
                        if len(parts) >= 3 and parts[1].isdigit():
                            (java if parts[2] == "java" else py if parts[2].startswith("python") else []).append(int(parts[1]))
                    f.write(json.dumps({"t": time.time(), "stage": self.stage, "java_rss_kb": max(java, default=0),
                                        "python_count": len(py), "python_rss_kb_sum": sum(py), "python_rss_kb_max": max(py, default=0)}) + "\n")
                    f.flush()
                self.stop_flag.wait(5)


def stage_samples(out, stage):
    docker_rows = [json.loads(l) for l in (out / "docker-stats.jsonl").read_text().splitlines() if l.strip()] if (out / "docker-stats.jsonl").exists() else []
    proc_rows = [json.loads(l) for l in (out / "procs.jsonl").read_text().splitlines() if l.strip()] if (out / "procs.jsonl").exists() else []
    d = [m for m in docker_rows if m["stage"] == stage and m.get("mem_bytes")]
    p = [m for m in proc_rows if m["stage"] == stage]
    return {"container_mem_max_mib": max((m["mem_bytes"] for m in d), default=0) / 1048576,
            "cpu_pct_avg": sum(m["cpu_pct"] for m in d) / len(d) if d else None,
            "pids_max": max((m["pids"] for m in d), default=0),
            "java_rss_max_mib": max((m["java_rss_kb"] for m in p), default=0) / 1024,
            "python_count_max": max((m["python_count"] for m in p), default=0),
            "python_rss_sum_max_mib": max((m["python_rss_kb_sum"] for m in p), default=0) / 1024,
            "python_rss_one_max_mib": max((m["python_rss_kb_max"] for m in p), default=0) / 1024}


def cgroup_events(env):
    r = rh.exec_app(env, "sh", "-c", "cat /sys/fs/cgroup/memory.events; echo peak $(cat /sys/fs/cgroup/memory.peak 2>/dev/null)", timeout=30)
    out = {}
    for line in (r.stdout or "").splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].isdigit():
            out[parts[0]] = int(parts[1])
    return out


def k6_burst_values(path):
    if not path.exists():
        return {"missing": True}
    data = json.loads(path.read_text())
    m = data.get("metrics", {})

    def val(name, field):
        return m.get(name, {}).get("values", {}).get(field)

    row = {c: val("n_burst_" + c, "count") or 0 for c in ["ok", "c409", "c4xx", "c429", "c503", "c5xx", "timeout"]}
    row["requests"] = sum(row.values())
    row.update({"p50_ms": val("lat_burst", "med"), "p95_ms": val("lat_burst", "p(95)"), "max_ms": val("lat_burst", "max")})
    row["share_status"] = {s: val("n_share_" + s, "count") or 0 for s in ["s200", "s202", "s4xx", "s429", "s503", "s5xx", "timeout"]}
    windows = []
    for w in range(100):
        k = f"{w:02d}"
        if "lat_probe_w" + k not in m and "n_probe_w" + k + "_ok" not in m and "n_probe_w" + k + "_bad" not in m:
            if w > PROBE_S // 5:
                break
            continue
        windows.append({"w": w, "from_s": w * 5, "p95_ms": val("lat_probe_w" + k, "p(95)"), "max_ms": val("lat_probe_w" + k, "max"),
                        "ok": val("n_probe_w" + k + "_ok", "count") or 0, "bad": val("n_probe_w" + k + "_bad", "count") or 0})
    row["probe_windows"] = windows
    row["setup"] = {k: v for k, v in (data.get("setup") or {}).items() if k != "versions"}
    return row


def recovery(windows):
    """몰림 전(0~PRE_S초) 창의 p95를 기준으로, 몰림 출발 뒤 그 창부터 끝까지 모두 p95 ≤ max(1초, 기준×2)이고 실패 0인 첫 창의 시작(몰림 출발 기준 초)."""
    base = [w["p95_ms"] for w in windows if w["from_s"] < PRE_S and w["p95_ms"]]
    limit = max(1000.0, 2 * max(base)) if base else 1000.0
    after = [w for w in windows if w["from_s"] >= PRE_S]
    for i, w in enumerate(after):
        if all((x["p95_ms"] or 0) <= limit and x["bad"] == 0 and x["ok"] > 0 for x in after[i:]):
            return {"recovered_after_s": w["from_s"] - PRE_S, "limit_ms": limit, "baseline_p95_ms": max(base) if base else None}
    return {"recovered_after_s": None, "limit_ms": limit, "baseline_p95_ms": max(base) if base else None}


def boot_and_warm(env, out, meta, sampler, procs, group):
    dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
    dc("up", "-d", "db", "kafka", "mock", "prometheus", env=env)
    dc("up", "-d", "app", env=dict(env, APP_CPUS="1"))
    sampler.start()
    procs.start()
    meta["startup_s_1cpu"] = rh.wait_healthy(env, 600)
    log(f"기동 완료 {meta['startup_s_1cpu']:.0f}초(1 CPU)")
    pid = rh.java_pid(env)
    flags = rh.exec_app(env, "jcmd", pid, "VM.flags").stdout or ""
    (out / "vm-flags.txt").write_text(flags)
    meta["vm_flags_check"] = {f: (f in flags) for f in ["UseG1GC", "UseSerialGC", "ReservedCodeCacheSize", "MaxMetaspaceSize", "TieredStopAtLevel"]}
    meta["app_limits"] = rh.docker("inspect", "-f", "{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} {{.HostConfig.NanoCpus}}", rh.app_id(env)).stdout.strip()
    rh.snapshot(env, out, "00-startup")
    sampler.stage = procs.stage = "seed"
    seed = dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-f", "/seed/seed.sql", env=env, check=False, timeout=600)
    seed4 = dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-f", "/seed4/seed_burst.sql", env=env, check=False, timeout=120)
    (out / "seed-output.txt").write_text((seed.stdout or "") + (seed.stderr or "") + (seed4.stdout or "") + (seed4.stderr or ""))
    if seed.returncode != 0 or seed4.returncode != 0:
        raise RuntimeError("seed 실패 — seed-output.txt 참고")
    for name, users, secs, offset, heavy in [("warmup", rh.WARMUP_USERS, rh.WARMUP_SECONDS, 15000, 0),
                                             ("warmup-heavy", rh.HEAVY_WARMUP_USERS, rh.HEAVY_WARMUP_SECONDS, 16000, 1)]:
        log(f"{name} {secs}초(1 CPU, {users}명)")
        sampler.stage = procs.stage = name
        p = k6(env, f"{group}-{name}", "/scripts/flow.js",
               {"USERS": users, "DURATION": f"{secs}s", "OFFSET": offset, "HEAVY": heavy}, secs + 240)
        (out / f"k6-{name}.log").write_text(k6_wait(p))
        if not rh.app_state(env).get("Running"):
            raise RuntimeError(f"{name} 중 앱 종료")


def wait_jobs(env, tag, cap, sampler_stage_setter):
    """source_url에 tag가 든 작업이 모두 끝날 때까지(PENDING·PROCESSING 0) 기다린다. 경과 초와 마지막 상태 집계."""
    start = time.time()
    last = {}
    while time.time() - start < cap:
        rows = psql(env, f"select status,count(*) from processing_jobs where source_url like '%{tag}%' group by status")
        last = {r[0]: int(r[1]) for r in rows if len(r) == 2}
        if sum(last.values()) and not (last.get("PENDING") or last.get("PROCESSING")):
            return time.time() - start, last, False
        if not sum(last.values()) and time.time() - start > 60:  # 공유가 모두 거절돼 작업이 없음
            return time.time() - start, last, False
        if not rh.app_state(env).get("Running"):
            return time.time() - start, last, False
        time.sleep(POLL)
    return time.time() - start, last, True


def job_rows(env, tag):
    cols = ["id", "user_id", "platform", "status", "analysis_status", "created", "finished", "updated", "error"]
    rows = psql(env, "select id,user_id,source_platform,status,coalesce(analysis_status,''),extract(epoch from created_at),"
                     "coalesce(extract(epoch from analysis_finished_at)::text,''),extract(epoch from updated_at),left(coalesce(error_message,''),120)"
                     f" from processing_jobs where source_url like '%{tag}%' order by id")
    out = []
    for r in rows:
        d = dict(zip(cols, r))
        try:
            end = float(d["finished"] or d["updated"])
            d["total_s"] = round(end - float(d["created"]), 1)
        except ValueError:
            d["total_s"] = None
        out.append(d)
    return out


def run_analysis(env, out, a, meta, sampler, procs):
    # 1 CPU 동안 분석 1개를 끝까지 한 번(Kafka 소비자·분석 경로 예열, 판정에 안 씀)
    sampler.stage = procs.stage = "warmup-share"
    p = k6(env, "warmshare", "/burst/burst.js", {"MODE": "share", "SHARE_KIND": "distinct", "USERS": 1, "SHARE_USER0": 200}, 150)
    (out / "k6-warmshare.log").write_text(k6_wait(p))
    meta["warmup_share"] = wait_jobs(env, "t59warmshare", 300, None)
    cases = []
    go_idle(env, out, meta, sampler, procs)
    for name, kind, k, user0, with_flow in ANALYSIS_CASES:
        if time.time() + WAIT_CAP + 200 > a.deadline:
            meta["stopped"] = f"시간 상한으로 {name} 전에 멈춤"
            break
        label = f"analysis-{a.rep}-{name}"
        tag = "t59" + re.sub(r"[^A-Za-z0-9]", "", label)
        sampler.stage = procs.stage = label
        log(f"경우 {label}: {kind} {k}개{' + 사용자 흐름 10명' if with_flow else ''}")
        t0 = time.time()
        ps = k6(env, label, "/burst/burst.js", {"MODE": "share", "SHARE_KIND": kind, "USERS": k, "SHARE_USER0": user0}, 180)
        pf = None
        if with_flow:
            pf = k6(env, label + "-flow", "/scripts/flow.js", {"USERS": MIXED_FLOW_USERS, "DURATION": f"{MIXED_FLOW_SECONDS}s",
                                                              "OFFSET": MIXED_FLOW_OFFSET, "HEAVY": 1}, MIXED_FLOW_SECONDS + 240)
        (out / f"k6-{label}.log").write_text(k6_wait(ps))
        waited, status, capped = wait_jobs(env, tag, WAIT_CAP, None)
        if pf:
            (out / f"k6-{label}-flow.log").write_text(k6_wait(pf))
        t1 = time.time()
        row = {"case": name, "kind": kind, "shares": k, "with_flow": with_flow, "t0": t0, "t1": t1, "wait_all_done_s": round(waited, 1),
               "job_status": status, "wait_capped": capped, "share": k6_burst_values(out / f"k6-{label}.json"),
               "jobs": job_rows(env, tag), "prom": rh.prom_stage(t0, t1), **stage_samples(out, label)}
        if pf:
            row["flow"] = rh.k6_values(out / f"k6-{label}-flow.json")
        finish_case(env, row, meta, cases, out)
        if meta.get("stopped"):
            break
        sampler.stage = procs.stage = f"cooldown-{name}"
        time.sleep(COOLDOWN)
    return cases


def go_idle(env, out, meta, sampler, procs):
    rh.snapshot(env, out, "01a-after-warmup-1cpu")
    rh.docker("update", "--cpus", "0.125", rh.app_id(env))
    meta["cpus_after_warmup"] = rh.docker("inspect", "-f", "{{.HostConfig.NanoCpus}}", rh.app_id(env)).stdout.strip()
    sampler.stage = procs.stage = "idle"
    time.sleep(IDLE)
    rh.snapshot(env, out, "01-warm-idle")


def finish_case(env, row, meta, cases, out):
    state = rh.app_state(env)
    row["app_running"] = bool(state.get("Running"))
    row["oom_killed"] = bool(state.get("OOMKilled"))
    row["exit_code"] = state.get("ExitCode")
    if row["app_running"]:
        row["cgroup"] = cgroup_events(env)
    cases.append(row)
    (out / "cases.json").write_text(json.dumps(cases, ensure_ascii=False, indent=1, default=str))
    b = row.get("burst") or row.get("share") or {}
    log(f"경우 {row['case']}{'-' + str(row.get('users')) if row.get('users') else ''}: 요청 {b.get('requests')}, p95 {b.get('p95_ms')}, 5xx {b.get('c5xx')},"
        f" 503 {b.get('c503')}, 409 {b.get('c409')}, 응답없음 {b.get('timeout')}, 작업 {row.get('job_status', '')},"
        f" 컨테이너 최대 {row['container_mem_max_mib']:.0f}MiB, 파이썬 최대 {row['python_count_max']}개 {row['python_rss_sum_max_mib']:.0f}MiB,"
        f" 앱 {'살아 있음' if row['app_running'] else '종료'}")
    if not row["app_running"]:
        meta["stopped"] = f"{row['case']}에서 앱 종료(OOMKilled={row['oom_killed']}, exit={row['exit_code']})"


def run_click(env, out, a, meta, sampler, procs):
    # 캐시 있음 경우용: 1 CPU 동안 장소 11 사진을 미리 채운다(최대 3번, 50초 시간 초과).
    sampler.stage = procs.stage = "prime-photo"
    meta["photo_prime"] = []
    for i in range(3):
        p = k6(env, f"prime{i}", "/burst/burst.js", {"MODE": "click", "CASE": "photo", "USERS": 1, "PLACE_ID": WARM_PLACE,
                                                    "PHOTO_TIMEOUT": "50s", "PRE_S": 0, "PROBE_S": 1}, 150)
        (out / f"k6-prime{i}.log").write_text(k6_wait(p))
        v = k6_burst_values(out / f"k6-prime{i}.json")
        meta["photo_prime"].append({"ok": v.get("ok"), "c503": v.get("c503"), "timeout": v.get("timeout"), "max_ms": v.get("max_ms")})
        if v.get("ok"):
            break
        time.sleep(15)  # 503이면 뒤채움 대기열이 찾아 둘 시간을 준다
    cases = []
    go_idle(env, out, meta, sampler, procs)
    for case in CLICK_CASES:
        for n in CLICK_USERS:
            if time.time() + PROBE_S + 200 > a.deadline:
                meta["stopped"] = f"시간 상한으로 {case}-{n} 전에 멈춤"
                break
            label = f"click-{a.rep}-{case}-u{n}"
            sampler.stage = procs.stage = label
            extra = {"MODE": "click", "CASE": "photo" if case.startswith("photo") else case, "USERS": n, "TRIP_ID": 1,
                     "EDIT_PLACE_ID": 1, "PRE_S": PRE_S, "PROBE_S": PROBE_S, "PROBE_USER": 300,
                     "PLACE_ID": COLD_PLACE[n] if case == "photo_cold" else WARM_PLACE}
            log(f"경우 {label} 시작")
            t0 = time.time()
            p = k6(env, label, "/burst/burst.js", extra, PROBE_S + 180)
            (out / f"k6-{label}.log").write_text(k6_wait(p))
            t1 = time.time()
            burst = k6_burst_values(out / f"k6-{label}.json")
            row = {"case": case, "users": n, "place_id": extra["PLACE_ID"] if case.startswith("photo") else None, "t0": t0, "t1": t1,
                   "burst": burst, "recovery": recovery(burst.get("probe_windows", [])), "prom": rh.prom_stage(t0, t1),
                   **stage_samples(out, label)}
            if case == "coedit" and rh.app_state(env).get("Running"):
                # 순서가 겹치거나 비지 않았는지(날마다 visit_order가 1..n 하나씩), 메모가 남았는지
                row["order_check"] = psql(env, "select i.day_number,count(*),count(distinct tp.visit_order),min(tp.visit_order),max(tp.visit_order)"
                                               " from trip_places tp join itineraries i on i.id=tp.itinerary_id where i.trip_id=1 group by 1 order by 1")
                row["memo_check"] = psql(env, "select version,left(coalesce(memo,''),40) from trip_places where id=1")
            finish_case(env, row, meta, cases, out)
            if meta.get("stopped"):
                break
            total = burst.get("requests") or 0
            bad = ((burst.get("c5xx") or 0) + (burst.get("timeout") or 0)) / total if total else 1.0
            row["bad_ratio"] = bad
            sampler.stage = procs.stage = f"cooldown-{case}-u{n}"
            time.sleep(COOLDOWN)
            if case in ("home", "trip", "coedit") and bad >= CLICK_BREAK:
                log(f"{case} {n}명에서 5xx+응답 없음 {bad:.0%} — 이 경우의 더 큰 N 생략")
                row["break_after"] = True
                break
        if meta.get("stopped"):
            break
        (out / "cases.json").write_text(json.dumps(cases, ensure_ascii=False, indent=1, default=str))
    return cases


START_LINE = re.compile(r"ProcessingJob (\d+) 파이프라인 시작\(([^,]+), 대기 (\d+)ms\)")


def log_job_waits(out):
    path = out / "app-log-masked.txt.gz"
    if not path.exists():
        return {}
    text = gzip.open(path, "rt").read()
    waits = {m.group(1): {"path": m.group(2), "queue_wait_ms": int(m.group(3))} for m in START_LINE.finditer(text)}
    counts = {"duplicate_skip": text.count("중복 분석 건너뜀"), "kafka_fallback": text.count("서버 안 대기열로 넘김"),
              "download_slot_wait": text.count("내려받기 분석 차례 대기"), "pipeline_timeout": text.count("파이프라인 실행 시간 초과"),
              "pipeline_fail": text.count("파이프라인 실행 실패"), "conflict_409_log": text.count("VERSION_CONFLICT")}
    return {"waits": waits, "counts": counts}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--group", required=True, choices=["analysis", "click"])
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR="main", BURST_DIR=str(HERE))
    jar_info = Path(os.environ["JAR_DIR"]) / "main.txt"
    meta = {"group": a.group, "rep": a.rep, "started": time.time(), "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "app_memory": os.environ.get("APP_MEMORY"), "thp_mode": os.environ.get("THP_MODE", "off"),
            "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip(), "cooldown_s": COOLDOWN, "wait_cap_s": WAIT_CAP}
    sampler = rh.StatsSampler(env, out / "docker-stats.jsonl")
    procs = ProcSampler(env, out / "procs.jsonl")
    cases = []
    try:
        log(f"회차 {a.group}-{a.rep}: 깨끗이 내림 (상한 {meta['app_memory']}, THP {meta['thp_mode']}, 설정 '{meta['app_extra_env']}')")
        boot_and_warm(env, out, meta, sampler, procs, a.group)
        cases = (run_analysis if a.group == "analysis" else run_click)(env, out, a, meta, sampler, procs)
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
        meta["log_jobs"] = log_job_waits(out)
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str))
        dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.group}-{a.rep} 끝: 경우 {len(cases)}개, {meta.get('stopped', '모두 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

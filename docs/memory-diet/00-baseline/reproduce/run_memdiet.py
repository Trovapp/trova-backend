"""서버 메모리 아끼기 0단계(#587) 복제 측정 한 회차. run_all.sh가 회차마다 부른다(사람 입력 없음).

순서: 깨끗이 내림 → 기동(1 CPU) → NMT '기동 직후' → seed → 예열 2분(1 CPU) → 0.125 CPU로 내림 → 60초 쉼 → NMT '예열 후'
→ 단계 부하(VU 10→400, 단계 60초) 동안 docker stats 5초 수집, 단계 중간 NMT, 단계 뒤 Prometheus 집계 → 앱이 죽거나
(5xx+응답 없음)이 20% 이상이면 멈춤 → 로그·상태 저장 → 내림.

사용: python3 run_memdiet.py --rep 1 --out <raw/replica/run-1 절대 경로> --deadline <epoch초>
환경: CERT_DIR, PRIVATE_DIR (run_all.sh가 정한다). 표준 라이브러리만 쓴다.
"""
import argparse
import gzip
import json
import os
import re
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
COMPOSE = str(HERE / "compose.yml")
PROJECT = "trova-memdiet-587"
PROM = "http://127.0.0.1:19197"
MOCK = "http://127.0.0.1:19196"
STAGES = [10, 25, 50, 100, 150, 200, 300, 400]
STAGE_SECONDS = 60
NMT_AT = 40  # 단계 시작 뒤 몇 초에 NMT를 찍을지
COOLDOWN = 20
BREAK_RATIO = 0.20
WARMUP_VUS = 3
WARMUP_SECONDS = 150


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def dc(*args, env=None, check=True, timeout=900, capture=True):
    cmd = ["docker", "compose", "-f", COMPOSE, "-p", PROJECT, *args]
    r = subprocess.run(cmd, env=env, capture_output=capture, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"실패: {' '.join(args[:3])} rc={r.returncode} {(r.stderr or '')[-800:]}")
    return r


def docker(*args, timeout=120):
    return subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout)


def get_json(url, timeout=15):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.load(r)


def app_id(env):
    return dc("ps", "-a", "-q", "app", env=env).stdout.strip()


def app_state(env):
    cid = app_id(env)
    if not cid:
        return {"Running": False, "missing": True}
    r = docker("inspect", "-f", "{{json .State}}", cid)
    return json.loads(r.stdout) if r.returncode == 0 else {"Running": False, "inspect_error": r.stderr[-200:]}


def probe():
    try:
        return get_json(MOCK + "/__probe", timeout=12)
    except Exception as e:
        return {"status": 0, "error": type(e).__name__}


def wait_healthy(env, limit_s):
    start = time.time()
    while time.time() - start < limit_s:
        p = probe()
        if p.get("status") == 200 and "UP" in p.get("body", ""):
            return time.time() - start
        st = app_state(env)
        if not st.get("Running", False) and not st.get("missing"):
            raise RuntimeError(f"앱이 기동 중 종료: {st}")
        time.sleep(3)
    raise RuntimeError("앱 health UP 대기 시간 초과")


def exec_app(env, *cmd, timeout=60):
    return dc("exec", "-T", "app", *cmd, env=env, check=False, timeout=timeout)


def java_pid(env):
    r = exec_app(env, "jcmd", "-l")
    for line in (r.stdout or "").splitlines():
        if "trova-backend" in line or ".jar" in line:
            return line.split()[0]
    return "1"


NMT_LINE = re.compile(r"^-\s+(.+?) \(reserved=(\d+)KB, committed=(\d+)KB\)")
NMT_TOTAL = re.compile(r"Total: reserved=(\d+)KB, committed=(\d+)KB")


def parse_nmt(text):
    out = {}
    m = NMT_TOTAL.search(text)
    if m:
        out["Total"] = {"reserved_kb": int(m.group(1)), "committed_kb": int(m.group(2))}
    for line in text.splitlines():
        m = NMT_LINE.match(line.strip())
        if m:
            out[m.group(1).strip()] = {"reserved_kb": int(m.group(2)), "committed_kb": int(m.group(3))}
    return out


def parse_status(text):
    out = {}
    for line in text.splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            if k in ("VmRSS", "VmHWM", "VmSwap", "RssAnon", "RssFile", "Threads"):
                out[k] = v.strip()
    return out


def snapshot(env, out, name):
    """NMT·힙·/proc·cgroup·파이썬 자식 메모리를 한 번에 찍는다. 앱 CPU를 잠깐 쓴다(jcmd)."""
    pid = java_pid(env)
    snap = {"name": name, "t": time.time(), "pid": pid}
    texts = {}
    for key, cmd in {
        "nmt": ["jcmd", pid, "VM.native_memory", "summary", "scale=KB"],
        "heap": ["jcmd", pid, "GC.heap_info"],
        "status": ["cat", f"/proc/{pid}/status"],
        "cgroup": ["sh", "-c", "echo current $(cat /sys/fs/cgroup/memory.current); echo peak $(cat /sys/fs/cgroup/memory.peak 2>/dev/null);"
                   " grep -E '^(anon|file|kernel|sock|shmem) ' /sys/fs/cgroup/memory.stat; cat /sys/fs/cgroup/memory.events"],
        # RSS가 NMT보다 얼마나 큰지(추적 밖 = glibc malloc 아레나·라이브러리 등) 가리는 근거. 운영에서 읽은 항목과 같은 것.
        "mem_detail": ["sh", "-c", f"cat /proc/{pid}/smaps_rollup; echo maps_lines $(wc -l < /proc/{pid}/maps);"
                       " echo nproc $(nproc); echo cpus_online $(getconf _NPROCESSORS_ONLN); uname -m; ldd --version | head -1;"
                       " echo thp $(cat /sys/kernel/mm/transparent_hugepage/enabled 2>/dev/null);"
                       f" tr '\\0' '\\n' < /proc/{pid}/environ | grep -E '^MALLOC_|^GLIBC_TUNABLES' || echo malloc_env none"],
        "children": ["sh", "-c","for s in /proc/[0-9]*/status; do n=$(grep -m1 '^Name:' $s | cut -f2); r=$(grep -m1 '^VmRSS:' $s | tr -s ' ' | cut -d' ' -f2); echo \"$n $r\"; done"],
    }.items():
        r = exec_app(env, *cmd, timeout=90)
        texts[key] = (r.stdout or "") + (("\n[stderr] " + r.stderr[-300:]) if r.returncode else "")
    snap["nmt"] = parse_nmt(texts["nmt"])
    snap["status"] = parse_status(texts["status"])
    cg = {}
    for line in texts["cgroup"].splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].isdigit():
            cg[parts[0]] = int(parts[1])
    snap["cgroup"] = cg
    py = [int(l.split()[1]) for l in texts["children"].splitlines() if l.startswith("python") and len(l.split()) == 2 and l.split()[1].isdigit()]
    snap["python"] = {"count": len(py), "rss_kb_sum": sum(py)}
    md = {}
    for line in texts["mem_detail"].splitlines():
        parts = line.replace(":", " ").split()
        if len(parts) >= 2 and parts[0] in ("Rss", "Anonymous", "AnonHugePages", "Private_Dirty", "Shared_Clean",
                                            "maps_lines", "nproc", "cpus_online"):
            md[parts[0]] = int(parts[1]) if parts[1].isdigit() else parts[1]
        elif parts and parts[0] in ("aarch64", "x86_64"):
            md["arch"] = parts[0]
        elif line.startswith(("MALLOC_", "GLIBC_TUNABLES", "malloc_env", "thp ")) or "GLIBC" in line:
            md.setdefault("notes", []).append(line.strip())
    snap["mem_detail"] = md
    m = re.search(r"total (\d+)K, used (\d+)K", texts["heap"])
    if m:
        snap["heap_kb"] = {"committed": int(m.group(1)), "used": int(m.group(2))}
    m = re.search(r"Metaspace\s+used (\d+)K, committed (\d+)K", texts["heap"])
    if m:
        snap["metaspace_kb"] = {"used": int(m.group(1)), "committed": int(m.group(2))}
    (out / "snapshots").mkdir(exist_ok=True)
    (out / "snapshots" / f"{name}.txt").write_text("\n\n".join(f"## {k}\n{v}" for k, v in texts.items()))
    with (out / "snapshots.jsonl").open("a") as f:
        f.write(json.dumps(snap, ensure_ascii=False) + "\n")
    total = snap["nmt"].get("Total", {}).get("committed_kb", 0) // 1024
    log(f"스냅숏 {name}: NMT 합계 {total}MiB, RSS {snap['status'].get('VmRSS')}, 스레드 {snap['status'].get('Threads')}, 파이썬 {snap['python']},"
        f" cgroup {snap['cgroup'].get('current', 0) // 1048576}MiB(상한 닿음 {snap['cgroup'].get('max')}회), 상세 {md}")
    return snap


UNIT = {"B": 1, "KiB": 1024, "MiB": 1024 ** 2, "GiB": 1024 ** 3, "kB": 1000, "MB": 1000 ** 2, "GB": 1000 ** 3}


def to_bytes(s):
    m = re.match(r"([\d.]+)\s*([A-Za-z]+)", s.strip())
    return float(m.group(1)) * UNIT.get(m.group(2), 1) if m else None


class StatsSampler(threading.Thread):
    """docker stats(데몬 쪽 값이라 앱 CPU를 쓰지 않는다)를 5초마다 저장한다."""

    def __init__(self, env, path):
        super().__init__(daemon=True)
        self.env, self.path, self.stop_flag = env, path, threading.Event()
        self.stage = "idle"

    def run(self):
        cid = app_id(self.env)
        with self.path.open("a") as f:
            while not self.stop_flag.is_set():
                r = docker("stats", "--no-stream", "--format", "{{json .}}", cid, timeout=30)
                if r.returncode == 0 and r.stdout.strip():
                    d = json.loads(r.stdout.strip().splitlines()[0])
                    used, limit = (d.get("MemUsage", "0B / 0B").split("/") + ["0B"])[:2]
                    f.write(json.dumps({"t": time.time(), "stage": self.stage, "mem_bytes": to_bytes(used),
                                        "limit_bytes": to_bytes(limit), "cpu_pct": float(d.get("CPUPerc", "0%").rstrip("%") or 0),
                                        "pids": int(d.get("PIDs", "0") or 0)}) + "\n")
                    f.flush()
                self.stop_flag.wait(5)


def prom(query, at):
    url = PROM + "/api/v1/query?" + urllib.parse.urlencode({"query": query, "time": at})
    try:
        res = get_json(url)["data"]["result"]
        return [{"labels": r["metric"], "value": float(r["value"][1])} for r in res]
    except Exception as e:
        return {"error": type(e).__name__}


def prom_stage(t0, t1):
    w = f"{max(15, int(t1 - t0))}s"
    q = {
        "heap_used_max_mib": f"max_over_time(sum(jvm_memory_used_bytes{{area='heap'}})[{w}:5s])/1048576",
        "heap_committed_max_mib": f"max_over_time(sum(jvm_memory_committed_bytes{{area='heap'}})[{w}:5s])/1048576",
        "nonheap_committed_mib_by_id": "sum by (id)(jvm_memory_committed_bytes{area='nonheap'})/1048576",
        "threads_live_max": f"max_over_time(jvm_threads_live_threads[{w}])",
        "threads_peak": "max(jvm_threads_peak_threads)",
        "gc_pause_max_s": f"max(max_over_time(jvm_gc_pause_seconds_max[{w}]))",
        "gc_pause_total_s": f"sum(increase(jvm_gc_pause_seconds_sum[{w}]))",
        "gc_count": f"sum(increase(jvm_gc_pause_seconds_count[{w}]))",
        "hikari_active_max": f"max(max_over_time(hikaricp_connections_active[{w}]))",
        "hikari_pending_max": f"max(max_over_time(hikaricp_connections_pending[{w}]))",
        "hikari_timeouts": f"sum(increase(hikaricp_connections_timeout_total[{w}]))",
        "hikari_acquire_max_s": f"max(max_over_time(hikaricp_connections_acquire_seconds_max[{w}]))",
        "executor_queued_max_by_name": f"max by (name)(max_over_time(executor_queued_tasks[{w}]))",
        "executor_active_max_by_name": f"max by (name)(max_over_time(executor_active_threads[{w}]))",
        "kafka_lag_max_by_topic": f"max by (topic)(max_over_time(kafka_consumer_fetch_manager_records_lag[{w}]))",
        "server_5xx": f"sum(increase(http_server_requests_seconds_count{{status=~'5..'}}[{w}]))",
        "server_5xx_by_uri_exception": f"sum by (uri,status,exception)(increase(http_server_requests_seconds_count{{status=~'5..'}}[{w}])) > 0",
        "process_cpu_max": f"max_over_time(process_cpu_usage[{w}])",
    }
    return {k: prom(v, t1) for k, v in q.items()}


def k6_values(path):
    if not path.exists():
        return {"missing": True}
    m = json.loads(path.read_text()).get("metrics", {})

    def val(name, field):
        return m.get(name, {}).get("values", {}).get(field)

    row = {"requests": val("http_reqs", "count") or 0, "rps": val("http_reqs", "rate") or 0,
           "p50_ms": val("lat_all", "med"), "p95_ms": val("lat_all", "p(95)"), "p99_ms": val("lat_all", "p(99)"),
           "max_ms": val("lat_all", "max"), "over_30s": val("n_over_30s", "count") or 0,
           "retry_after": val("n_retry_after", "count") or 0, "status_500": val("n_status_500", "count") or 0}
    for c in ["ok", "c4xx", "c429", "c503", "c5xx", "timeout"]:
        row[c] = val("n_" + c, "count") or 0
    row["by_name"] = {}
    for n in ["detail", "trips", "places", "memo", "photo", "share"]:
        row["by_name"][n] = {"p95_ms": val("lat_" + n, "p(95)"), "count": val("lat_" + n, "count") or 0,
                             **{c: val(f"n_{n}_{c}", "count") or 0 for c in ["ok", "c4xx", "c429", "c503", "c5xx", "timeout"]}}
    return row


def run_k6(env, label, vus, seconds, offset, mix="full"):
    return subprocess.Popen(["docker", "compose", "-f", COMPOSE, "-p", PROJECT, "--profile", "load", "run", "--rm",
                             "-e", f"VUS={vus}", "-e", f"DURATION={seconds}s", "-e", f"LABEL={label}", "-e", f"OFFSET={offset}",
                             "-e", f"MIX={mix}",
                             "k6", "run", "--quiet", "/scripts/load.js"], env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)


MASK = [(re.compile(r"Bearer [A-Za-z0-9._-]+"), "Bearer ***"), (re.compile(r"eyJ[A-Za-z0-9._-]{10,}"), "***"),
        (re.compile(r"(key=)[^&\s\"]+", re.I), r"\1***")]


def save_logs(env, out):
    r = dc("logs", "--no-color", "app", env=env, check=False, timeout=180)
    text = r.stdout or ""
    for pat, rep in MASK:
        text = pat.sub(rep, text)
    with gzip.open(out / "app-log-masked.txt.gz", "wt") as f:
        f.write(text)
    keys = ["OutOfMemoryError", "Terminating due to", "SQLTransientConnectionException", "Connection is not available",
            "TaskRejectedException", "RejectedExecutionException", "AsyncRequestTimeoutException", "SocketTimeoutException",
            "API 오류 status=5", "HikariPool", "Killed"]
    counts = {k: text.count(k) for k in keys}
    (out / "app-log-counts.json").write_text(json.dumps(counts, ensure_ascii=False, indent=1))
    return counts


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    ap.add_argument("--scenario", default="main")
    ap.add_argument("--warmup-mix", default="light", help="예열 부하 혼합(load.js MIX)")
    ap.add_argument("--stage-mix", default="full", help="단계 부하 혼합(load.js MIX)")
    ap.add_argument("--calibrate", action="store_true", help="예열 뒤 쉼 스냅숏까지만(단계 부하 없음)")
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, EVIDENCE_DIR=str(out))
    meta = {"rep": a.rep, "scenario": a.scenario, "fake_image_kib": os.environ.get("FAKE_IMAGE_KIB", "600"),
            "started": time.time(), "stages_planned": [] if a.calibrate else STAGES, "stage_seconds": STAGE_SECONDS,
            "warmup_vus": WARMUP_VUS, "warmup_seconds": WARMUP_SECONDS, "warmup_mix": a.warmup_mix,
            "stage_mix": None if a.calibrate else a.stage_mix, "calibrate": a.calibrate,
            "app_memory": os.environ.get("APP_MEMORY", "659m"),
            "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip() if os.environ.get("APP_EXTRA_ENV") else ""}
    rows = []
    sampler = None
    try:
        log(f"회차 {a.scenario}-{a.rep}: 깨끗이 내림 (상한 {meta['app_memory']}, 예열 {a.warmup_mix}, 단계 {meta['stage_mix']},"
            f" 추가 환경 '{meta['app_extra_env'] or '없음'}')")
        dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        dc("up", "-d", "db", "kafka", "mock", "prometheus", env=env)
        dc("up", "-d", "app", env=dict(env, APP_CPUS="1"))
        # 첫 두 실행은 예열 중 죽어 추이가 없었다 — 기동부터 docker stats(5초)를 남긴다.
        sampler = StatsSampler(env, out / "docker-stats.jsonl")
        sampler.stage = "boot"
        sampler.start()
        meta["startup_s_1cpu"] = wait_healthy(env, 900)
        log(f"기동 완료 {meta['startup_s_1cpu']:.0f}초(1 CPU)")
        meta["java_version"] = (exec_app(env, "jcmd", java_pid(env), "VM.version").stdout or "").strip().splitlines()[1:3]
        meta["app_limits"] = docker("inspect", "-f", "{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} {{.HostConfig.NanoCpus}}", app_id(env)).stdout.strip()
        snapshot(env, out, "00-startup")
        sampler.stage = "seed"
        seed =dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-f", "/seed/seed.sql", env=env, check=False, timeout=600)
        (out / "seed-output.txt").write_text((seed.stdout or "") + (seed.stderr or ""))
        if seed.returncode != 0:
            raise RuntimeError("seed 실패 — seed-output.txt 참고")
        # 첫 실행(10 VU 동시 시작)은 예열 중 사진 요청이 몰려 앱이 죽었다 — 예열은 3 VU로 완만하게.
        # 두 번째 실행(3 VU, 사진·공유 포함)도 예열 35초쯤 죽었다 — 기본 예열은 무거운 일 없이(light) 기능 경로만 데우고,
        # 무거운 일은 단계 부하에서 docker stats·스냅숏과 함께 본다. 큰 사진 회차만 예열에 사진을 넣는다(--warmup-mix photo).
        log(f"예열 {WARMUP_SECONDS}초(1 CPU, {WARMUP_VUS} VU, {a.warmup_mix})")
        sampler.stage = f"warmup-{a.warmup_mix}"
        p = run_k6(env, f"{a.scenario}-rep{a.rep}-warmup", WARMUP_VUS, WARMUP_SECONDS, 15000, a.warmup_mix)
        (out / "k6-warmup.log").write_text(p.communicate(timeout=WARMUP_SECONDS + 300)[0])
        meta["warmup"] = k6_values(out / f"k6-{a.scenario}-rep{a.rep}-warmup.json")
        state = app_state(env)
        if not state.get("Running"):
            meta["stopped"] = (f"예열({WARMUP_VUS} VU, 1 CPU, {a.warmup_mix}) 중 앱 종료(OOMKilled={state.get('OOMKilled')},"
                               f" exit={state.get('ExitCode')}, 종료 시각 {state.get('FinishedAt')})")
            raise RuntimeError(meta["stopped"])
        snapshot(env, out, "01a-after-warmup-1cpu")
        docker("update", "--cpus", "0.125", app_id(env))
        meta["cpus_after_warmup"] = docker("inspect", "-f", "{{.HostConfig.NanoCpus}}", app_id(env)).stdout.strip()
        sampler.stage = "idle"
        time.sleep(60)
        snapshot(env, out, "01-warm-idle")
        if a.calibrate:
            meta["stopped"] = "보정 회차 — 단계 부하 없음"
            raise RuntimeError(meta["stopped"])
        offset = 0
        for i, vus in enumerate(STAGES):
            if time.time() + STAGE_SECONDS + 200 > a.deadline:
                meta["stopped"] = f"시간 상한으로 {vus} VU 전에 멈춤"
                break
            label = f"{a.scenario}-rep{a.rep}-vu{vus}"
            sampler.stage = label
            log(f"단계 {label} 시작")
            t0 = time.time()
            p = run_k6(env, label, vus, STAGE_SECONDS, offset, a.stage_mix)
            offset += vus * 1000
            time.sleep(NMT_AT)
            snap = None
            if app_state(env).get("Running"):
                snap = snapshot(env, out, f"{10 + i:02d}-load-vu{vus}")
            k6_out = p.communicate(timeout=STAGE_SECONDS + 200)[0]
            t1 = time.time()
            (out / f"k6-{label}.log").write_text(k6_out)
            row = {"label": label, "vus": vus, "t0": t0, "t1": t1, **k6_values(out / f"k6-{label}.json")}
            state = app_state(env)
            row["app_running"] = bool(state.get("Running"))
            row["oom_killed"] = bool(state.get("OOMKilled"))
            row["exit_code"] = state.get("ExitCode")
            row["prom"] = prom_stage(t0, t1)
            if snap:
                row["nmt_total_mib"] = snap["nmt"].get("Total", {}).get("committed_kb", 0) / 1024
                row["rss"] = snap["status"].get("VmRSS")
                row["threads"] = snap["status"].get("Threads")
                row["cgroup_mib"] = snap["cgroup"].get("current", 0) / 1048576
                row["python"] = snap["python"]
            mem = [json.loads(l) for l in (out / "docker-stats.jsonl").read_text().splitlines() if l.strip()]
            mem = [m for m in mem if m["stage"] == label and m.get("mem_bytes")]
            row["container_mem_max_mib"] = max((m["mem_bytes"] for m in mem), default=0) / 1048576
            row["pids_max"] = max((m["pids"] for m in mem), default=0)
            total = row.get("requests") or 0
            bad = (row.get("c5xx") or 0) + (row.get("timeout") or 0)
            row["bad_ratio"] = bad / total if total else 1.0
            rows.append(row)
            (out / "stages.json").write_text(json.dumps(rows, ensure_ascii=False, indent=1))
            log(f"단계 {label}: 요청 {total}, p95 {row.get('p95_ms')}, 5xx {row.get('c5xx')}, 503 {row.get('c503')}, 429 {row.get('c429')},"
                f" 응답없음 {row.get('timeout')}, 앱 {'살아 있음' if row['app_running'] else '종료'}, 컨테이너 최대 {row['container_mem_max_mib']:.0f}MiB")
            if not row["app_running"]:
                meta["stopped"] = f"{vus} VU에서 앱 종료(OOMKilled={row['oom_killed']}, exit={row['exit_code']})"
                break
            if row["bad_ratio"] >= BREAK_RATIO:
                meta["stopped"] = f"{vus} VU에서 5xx+응답 없음 {row['bad_ratio']:.0%} — 이후 단계 생략"
                break
            sampler.stage = f"cooldown-after-vu{vus}"
            time.sleep(COOLDOWN)
        if app_state(env).get("Running"):
            snapshot(env, out, "99-after")
    except Exception as e:  # 실패도 기록하고 내린다. 예열 중 앱 종료는 측정 결과(stopped)이지 도구 오류가 아니다.
        if str(e) != meta.get("stopped"):
            meta["error"] = f"{type(e).__name__}: {e}"
            log("오류:", meta["error"])
        else:
            log("결과:", meta["stopped"])
    finally:
        if sampler:
            sampler.stop_flag.set()
        meta["final_state"] = app_state(env)
        try:
            meta["log_counts"] = save_logs(env, out)
            meta["fake_external_calls"] = get_json(MOCK + "/__stats")
        except Exception as e:
            meta["collect_error"] = type(e).__name__
        meta["finished"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1, default=str))
        dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        log(f"회차 {a.rep} 끝: {meta.get('stopped', '모든 단계 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

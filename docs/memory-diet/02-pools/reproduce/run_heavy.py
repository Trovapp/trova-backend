"""서버 메모리 아끼기 2단계(T57, #594) 복제 측정 한 회차. run_all.sh가 (JAR, 설정, 회차)마다 부른다(사람 입력 없음). 표준 라이브러리만.

3단계 run_heavy.py를 복사했다. 바꾼 점(순서·부하·멈춤 기준은 같다):
- 프로젝트 이름 trova-memdiet-t57. 스냅숏의 환경 변수 확인에 SERVER_TOMCAT_*(후A의 스레드 200)를 더했다.
- 스냅숏마다 스레드 덤프(jcmd Thread.print)를 gzip으로 따로 남기고, 요청 처리 스레드(http-nio-*-exec-*)가 그 순간 무엇을
  하고 있었는지 센다: 쉼(일 기다림)·DB 연결 기다림(Hikari)·DB 쿼리·외부 호출 소켓 읽기·잠자기(재시도 대기)·무거운 경로 자리 기다림·그 밖에 실행 중.
  3단계 50명 단계는 앱이 바빠 Prometheus 수집이 비었으므로, 무엇을 기다렸는지를 스레드 덤프와 앱 로그(Hikari)로 본다.
- k6 카운터 셋(503 중 DB 혼잡, 5초 안에 끝난 503, 25초 넘어 끝난 5xx)과 Prometheus trova_db_pool_busy_total(누적)을 더했다.
- 앱 로그 키워드에 ProcessingJob 처리 실패·Hikari 하우스키핑 줄을 더했다(백그라운드 작업이 짧은 대기 시간에 실패하는지 본다).

아래는 3단계 설명 그대로다.

서버 메모리 아끼기 3단계(T56, #593) 복제 측정 한 회차.

1단계 run_jvmflags.py를 복사했다. 바꾼 점:
- --jar before|after: 회차마다 실행할 JAR(compose의 APP_JAR). --config는 configs/*.env 이름(c1-base·c5-c1only), 회차 이름은 <jar>-<config>.
- Prometheus 단계 집계에 무거운 경로 제한 지표(trova_heavy_rejected_total 증가, trova_heavy_active 최대)를 더했다. before JAR에는 이 지표가 없어 빈 값이다.
- 503은 의도한 빠른 거절이라 멈춤 기준(5xx+응답 없음 20%)에 넣지 않는다(1단계와 같다).

아래는 1단계 설명 그대로다.

0단계 run_memdiet.py와 같은 순서·같은 스냅숏이고, 바꾼 점은:
- 부하: 사용자 흐름(flow.js), 단위는 동시 접속 사용자 수. 단계 10 → 25 → 50 → 100명, 단계 120초(세션이 길어서 0단계 60초보다 길게).
- 설정: APP_EXTRA_ENV(configs/*.env)의 JDK_JAVA_OPTIONS·MALLOC_ARENA_MAX. 기동 직후 VM.flags로 실제 적용을 확인해 meta에 남긴다.
- 스냅숏에 THP 상태(/proc/<pid>/status THP_enabled, smaps AnonHugePages)를 같이 남긴다.

순서: 깨끗이 내림 → 기동(1 CPU) → 스냅숏 → seed → 예열 150초(1 CPU, 5명, 무거운 일 없음)
→ 사진 경로 예열 90초(1 CPU, 3명, 사진 포함, 판정에 안 씀) → 0.125 CPU → 60초 쉼 → 스냅숏
→ 단계(단계마다 80초에 스냅숏, 끝나면 Prometheus 집계, 20초 쉼) → 앱 종료나 (5xx+응답 없음) 20% 이상이면 멈춤 → 로그 저장 → 내림.
사용: python3 run_heavy.py --jar after --config c1-base --rep 1 --out <절대 경로> --deadline <epoch초>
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
PROJECT = "trova-memdiet-t57"
PROM = "http://127.0.0.1:19197"
MOCK = "http://127.0.0.1:19196"
STAGES = [10, 25, 50, 100]
STAGE_SECONDS = 120
SNAP_AT = 80
COOLDOWN = 20
BREAK_RATIO = 0.20
WARMUP_USERS = 5
WARMUP_SECONDS = 150
HEAVY_WARMUP_USERS = 3
HEAVY_WARMUP_SECONDS = 90
STEPS = ["home", "trip", "place_detail", "photo", "memo", "order", "gap", "alternatives", "share", "pending"]
CLASSES = ["ok", "c4xx", "c429", "c503", "c5xx", "timeout"]


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def dc(*args, env=None, check=True, timeout=900):
    r = subprocess.run(["docker", "compose", "-f", COMPOSE, "-p", PROJECT, *args], env=env, capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"실패: {' '.join(args[:3])} rc={r.returncode} {(r.stderr or '')[-800:]}")
    return r


def docker(*args, timeout=120):
    try:
        return subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(args, 124, "", "timeout")


def get_json(url, timeout=15):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.load(r)


def app_id(env):
    return dc("ps", "-a", "-q", "app", env=env, check=False, timeout=60).stdout.strip()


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
    # 0단계 main-1은 상한 직전에서 jcmd가 60초 응답하지 않아 도구 전체가 멈췄다 — 시간 초과는 오류가 아니라 '응답 없음'으로 남긴다.
    try:
        return dc("exec", "-T", "app", *cmd, env=env, check=False, timeout=timeout)
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(cmd, 124, "", f"시간 초과 {timeout}초")


def java_pid(env):
    r = exec_app(env, "jcmd", "-l", timeout=30)
    for line in (r.stdout or "").splitlines():
        if ".jar" in line or "trova-backend" in line:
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


EXEC_THREAD = re.compile(r'^"(http-nio-\d+-exec-\d+)"')
THREAD_KINDS = ["idle", "db_wait", "db_query", "heavy_wait", "list_wait", "sleep", "external_io", "running", "other"]


def classify_exec(block):
    """요청 처리 스레드 하나의 스택(문자열)을 무엇을 하고 있었는지로 나눈다. 위에서부터 먼저 맞는 것."""
    if "com.zaxxer.hikari.pool.HikariPool.getConnection" in block:
        return "db_wait"  # 풀(고정 10개)에서 연결을 기다리는 중
    if "org.postgresql" in block:
        return "db_query"  # 연결을 쥐고 쿼리 중(소켓 읽기 포함)
    if "HeavyWorkLimiter" in block:
        return "heavy_wait"
    if "UserListReads" in block and "CompletableFuture" in block:
        return "list_wait"  # 같은 사용자 목록을 읽는 다른 요청의 결과 기다림(ADR 0062)
    if "java.lang.Thread.sleep" in block:
        return "sleep"  # 외부 API 재시도 사이 대기 등
    if "TaskQueue.take" in block or "TaskQueue.poll" in block:
        return "idle"
    if any(k in block for k in ("SocketDispatcher.read", "NioSocketImpl", "SSLSocketImpl", "jdk.internal.net.http", "sun.nio.ch.Net.poll",
                                "CompletableFuture.get", "CompletableFuture.join")):
        return "external_io"
    if "java.lang.Thread.State: RUNNABLE" in block:
        return "running"
    return "other"


def summarize_threads(text):
    blocks = text.split("\n\n")
    kinds = {k: 0 for k in THREAD_KINDS}
    total = 0
    for b in blocks:
        b = b.strip("\n")
        if b.startswith('"'):
            total += 1
        if EXEC_THREAD.match(b):
            kinds[classify_exec(b)] += 1
    return {"all": total, "exec": sum(kinds.values()), **kinds}


def snapshot(env, out, name):
    """NMT·힙·/proc·cgroup·THP·파이썬 자식 메모리. jcmd가 앱 CPU를 잠깐 쓴다."""
    pid = java_pid(env)
    snap = {"name": name, "t": time.time(), "pid": pid}
    texts = {}
    for key, cmd in {
        "nmt": ["jcmd", pid, "VM.native_memory", "summary", "scale=KB"],
        "heap": ["jcmd", pid, "GC.heap_info"],
        "status": ["cat", f"/proc/{pid}/status"],
        "cgroup": ["sh", "-c", "echo current $(cat /sys/fs/cgroup/memory.current); echo peak $(cat /sys/fs/cgroup/memory.peak 2>/dev/null);"
                   " grep -E '^(anon|file|kernel|sock|shmem|anon_thp) ' /sys/fs/cgroup/memory.stat; cat /sys/fs/cgroup/memory.events"],
        "mem_detail": ["sh", "-c", f"grep -E '^(Rss|Anonymous|AnonHugePages|Private_Dirty|Shared_Clean):' /proc/{pid}/smaps_rollup;"
                       " echo thp_sys $(cat /sys/kernel/mm/transparent_hugepage/enabled 2>/dev/null);"
                       f" tr '\\0' '\\n' < /proc/{pid}/environ | grep -E '^(MALLOC_|GLIBC_TUNABLES|JDK_JAVA_OPTIONS|THP_MODE|SERVER_TOMCAT_)' || echo env none"],
        "children": ["sh", "-c", "for s in /proc/[0-9]*/status; do n=$(grep -m1 '^Name:' $s | cut -f2); r=$(grep -m1 '^VmRSS:' $s | tr -s ' ' | cut -d' ' -f2); echo \"$n $r\"; done"],
    }.items():
        r = exec_app(env, *cmd, timeout=60)
        texts[key] = (r.stdout or "") + (("\n[stderr] " + (r.stderr or "")[-300:]) if r.returncode else "")
    snap["nmt"] = parse_nmt(texts["nmt"])
    st = {}
    for line in texts["status"].splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            if k in ("VmRSS", "VmHWM", "VmSwap", "RssAnon", "RssFile", "Threads", "THP_enabled"):
                st[k] = v.strip()
    snap["status"] = st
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
        if len(parts) >= 2 and parts[1].isdigit():
            md[parts[0]] = int(parts[1])
        elif line.strip():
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
    # 2단계: 스레드 덤프는 커서(스레드 200개면 수백 KiB) gzip으로 따로 두고, 요약만 jsonl에 넣는다.
    td = exec_app(env, "jcmd", pid, "Thread.print", timeout=60)
    td_text = td.stdout or ""
    with gzip.open(out / "snapshots" / f"{name}-threads.txt.gz", "wt") as f:
        f.write(td_text + (("\n[stderr] " + (td.stderr or "")[-300:]) if td.returncode else ""))
    snap["threads"] = summarize_threads(td_text) if td.returncode == 0 else {"error": td.returncode}
    with (out / "snapshots.jsonl").open("a") as f:
        f.write(json.dumps(snap, ensure_ascii=False) + "\n")
    log(f"스냅숏 {name}: NMT {snap['nmt'].get('Total', {}).get('committed_kb', 0) // 1024}MiB, RSS {st.get('VmRSS')}, THP {st.get('THP_enabled')},"
        f" AnonHuge {md.get('AnonHugePages')}kB, 스레드 {st.get('Threads')}, cgroup {cg.get('current', 0) // 1048576}MiB(상한 닿음 {cg.get('max')}회),"
        f" 요청 스레드 {snap['threads']}")
    return snap


UNIT = {"B": 1, "KiB": 1024, "MiB": 1024 ** 2, "GiB": 1024 ** 3, "kB": 1000, "MB": 1000 ** 2, "GB": 1000 ** 3}


def to_bytes(s):
    m = re.match(r"([\d.]+)\s*([A-Za-z]+)", s.strip())
    return float(m.group(1)) * UNIT.get(m.group(2), 1) if m else None


class StatsSampler(threading.Thread):
    """docker stats(데몬 쪽 값이라 앱 CPU를 쓰지 않는다) 5초마다."""

    def __init__(self, env, path):
        super().__init__(daemon=True)
        self.env, self.path, self.stop_flag = env, path, threading.Event()
        self.stage = "boot"

    def run(self):
        cid = app_id(self.env)
        with self.path.open("a") as f:
            while not self.stop_flag.is_set():
                r = docker("stats", "--no-stream", "--format", "{{json .}}", cid, timeout=30)
                if r.returncode == 0 and r.stdout.strip():
                    d = json.loads(r.stdout.strip().splitlines()[0])
                    used, limit = (d.get("MemUsage", "0B / 0B").split("/") + ["0B"])[:2]
                    f.write(json.dumps({"t": time.time(), "stage": self.stage, "mem_bytes": to_bytes(used), "limit_bytes": to_bytes(limit),
                                        "cpu_pct": float(d.get("CPUPerc", "0%").rstrip("%") or 0), "pids": int(d.get("PIDs", "0") or 0)}) + "\n")
                    f.flush()
                self.stop_flag.wait(5)


def prom(query, at):
    try:
        res = get_json(PROM + "/api/v1/query?" + urllib.parse.urlencode({"query": query, "time": at}))["data"]["result"]
        return [{"labels": r["metric"], "value": float(r["value"][1])} for r in res]
    except Exception as e:
        return {"error": type(e).__name__}


def prom_stage(t0, t1):
    w = f"{max(15, int(t1 - t0))}s"
    q = {
        "heap_used_max_mib": f"max_over_time(sum(jvm_memory_used_bytes{{area='heap'}})[{w}:5s])/1048576",
        "nonheap_committed_mib_by_id": "sum by (id)(jvm_memory_committed_bytes{area='nonheap'})/1048576",
        "threads_live_max": f"max_over_time(jvm_threads_live_threads[{w}])",
        "gc_pause_max_s": f"max(max_over_time(jvm_gc_pause_seconds_max[{w}]))",
        "gc_pause_total_s": f"sum(increase(jvm_gc_pause_seconds_sum[{w}]))",
        "gc_count": f"sum(increase(jvm_gc_pause_seconds_count[{w}]))",
        "hikari_pending_max": f"max(max_over_time(hikaricp_connections_pending[{w}]))",
        "hikari_timeouts": f"sum(increase(hikaricp_connections_timeout_total[{w}]))",
        "server_5xx": f"sum(increase(http_server_requests_seconds_count{{status=~'5..'}}[{w}]))",
        "server_5xx_by_uri_exception": f"sum by (uri,status,exception)(increase(http_server_requests_seconds_count{{status=~'5..'}}[{w}])) > 0",
        "process_cpu_max": f"max_over_time(process_cpu_usage[{w}])",
        "process_cpu_avg": f"avg_over_time(process_cpu_usage[{w}])",
        "heavy_rejected": f"sum by (lane)(increase(trova_heavy_rejected_total[{w}]))",
        "heavy_active_max": f"max by (lane)(max_over_time(trova_heavy_active[{w}]))",
        "server_503_by_uri": f"sum by (uri)(increase(http_server_requests_seconds_count{{status='503'}}[{w}])) > 0",
        # 2단계: DB 연결 대기 초과 503 누적(after에만 있음). 바쁠 때 수집이 비어도 누적값이라 단계 사이 차이로 본다.
        "db_busy_total_last": "max(last_over_time(trova_db_pool_busy_total[30m]))",
    }
    return {k: prom(v, t1) for k, v in q.items()}


def k6_values(path):
    if not path.exists():
        return {"missing": True}
    m = json.loads(path.read_text()).get("metrics", {})

    def val(name, field):
        return m.get(name, {}).get("values", {}).get(field)

    # 요청 수는 결과 종류별 Counter의 합으로 센다. Trend(lat_*)에는 count가 없다(summaryTrendStats에 넣지 않음) —
    # 첫 실행은 이것을 읽어 요청 0 → '5xx+응답 없음 100%'로 잘못 멈췄다.
    row = {"requests": sum(val("n_" + c, "count") or 0 for c in CLASSES), "p50_ms": val("lat_all", "med"), "p95_ms": val("lat_all", "p(95)"),
           "p99_ms": val("lat_all", "p(99)"), "max_ms": val("lat_all", "max"), "over_30s": val("n_over_30s", "count") or 0,
           "retry_after": val("n_retry_after", "count") or 0, "sessions": val("n_sessions", "count") or 0,
           "sse_held": val("n_sse_held", "count") or 0, "sse_bad": {c: val("n_sse_" + c, "count") or 0 for c in CLASSES},
           "c503_db": val("n_503_db", "count") or 0, "c503_fast": val("n_503_fast", "count") or 0, "c5xx_slow": val("n_5xx_slow", "count") or 0}
    for c in CLASSES:
        row[c] = val("n_" + c, "count") or 0
    row["by_step"] = {s: {"p95_ms": val("lat_" + s, "p(95)"), "count": sum(val(f"n_{s}_{c}", "count") or 0 for c in CLASSES),
                          **{c: val(f"n_{s}_{c}", "count") or 0 for c in CLASSES}} for s in STEPS}
    return row


def run_k6(env, label, users, seconds, offset, heavy):
    return subprocess.Popen(["docker", "compose", "-f", COMPOSE, "-p", PROJECT, "--profile", "load", "run", "--rm",
                             "-e", f"USERS={users}", "-e", f"DURATION={seconds}s", "-e", f"LABEL={label}", "-e", f"OFFSET={offset}",
                             "-e", f"HEAVY={1 if heavy else 0}", "k6", "run", "--quiet", "/scripts/flow.js"],
                            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def k6_wait(p, limit):
    try:
        return p.communicate(timeout=limit)[0]
    except subprocess.TimeoutExpired:
        p.kill()
        return (p.communicate()[0] or "") + f"\n[run_jvmflags] k6가 {limit}초 안에 끝나지 않아 멈춤"


MASK = [(re.compile(r"Bearer [A-Za-z0-9._-]+"), "Bearer ***"), (re.compile(r"eyJ[A-Za-z0-9._-]{10,}"), "***"),
        (re.compile(r"(key=)[^&\s\"]+", re.I), r"\1***")]


def save_logs(env, out):
    r = dc("logs", "--no-color", "app", env=env, check=False, timeout=180)
    text = r.stdout or ""
    for pat, rep in MASK:
        text = pat.sub(rep, text)
    with gzip.open(out / "app-log-masked.txt.gz", "wt") as f:
        f.write(text)
    keys = ["OutOfMemoryError", "Terminating due to", "Connection is not available", "TaskRejectedException", "RejectedExecutionException",
            "AsyncRequestTimeoutException", "SocketTimeoutException", "API 오류 status=5", "HikariPool", "Killed", "CodeCache is full",
            "Metaspace", "thp_off_exec", "Picked up JDK_JAVA_OPTIONS", "처리 실패", "cleanup stats", "API 오류 status=503"]
    counts = {k: text.count(k) for k in keys}
    (out / "app-log-counts.json").write_text(json.dumps(counts, ensure_ascii=False, indent=1))
    return counts


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True, choices=["before", "after"])
    ap.add_argument("--config", required=True)
    ap.add_argument("--rep", type=int, required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--deadline", type=float, required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, EVIDENCE_DIR=str(out), APP_JAR=a.jar)
    jar_info = Path(os.environ["JAR_DIR"]) / f"{a.jar}.txt"
    run_name = f"{a.jar}-{a.config}"
    meta = {"config": run_name, "jar": a.jar, "jvm_config": a.config,
            "jar_info": jar_info.read_text().strip() if jar_info.exists() else None,
            "rep": a.rep, "started": time.time(), "stages_planned_users": STAGES, "stage_seconds": STAGE_SECONDS,
            "warmup_users": WARMUP_USERS, "warmup_seconds": WARMUP_SECONDS, "app_memory": os.environ.get("APP_MEMORY"),
            "thp_mode": os.environ.get("THP_MODE", "off"), "fake_image_kib": os.environ.get("FAKE_IMAGE_KIB", "600"),
            "app_extra_env": Path(os.environ["APP_EXTRA_ENV"]).read_text().strip()}
    rows = []
    sampler = None
    try:
        log(f"회차 {run_name}-{a.rep}: 깨끗이 내림 (상한 {meta['app_memory']}, THP {meta['thp_mode']}, 설정 '{meta['app_extra_env']}')")
        dc("--profile", "load", "down", "-v", "--remove-orphans", env=env, check=False)
        dc("up", "-d", "db", "kafka", "mock", "prometheus", env=env)
        dc("up", "-d", "app", env=dict(env, APP_CPUS="1"))
        sampler = StatsSampler(env, out / "docker-stats.jsonl")
        sampler.start()
        meta["startup_s_1cpu"] = wait_healthy(env, 600)
        log(f"기동 완료 {meta['startup_s_1cpu']:.0f}초(1 CPU)")
        pid = java_pid(env)
        meta["java_version"] = (exec_app(env, "jcmd", pid, "VM.version").stdout or "").strip().splitlines()[1:3]
        flags = exec_app(env, "jcmd", pid, "VM.flags").stdout or ""
        (out / "vm-flags.txt").write_text(flags)
        meta["vm_flags_check"] = {f: (f in flags) for f in ["UseG1GC", "UseSerialGC", "ReservedCodeCacheSize", "MaxMetaspaceSize", "TieredStopAtLevel"]}
        meta["app_limits"] = docker("inspect", "-f", "{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} {{.HostConfig.NanoCpus}}", app_id(env)).stdout.strip()
        snapshot(env, out, "00-startup")
        sampler.stage = "seed"
        seed = dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-f", "/seed/seed.sql", env=env, check=False, timeout=600)
        (out / "seed-output.txt").write_text((seed.stdout or "") + (seed.stderr or ""))
        if seed.returncode != 0:
            raise RuntimeError("seed 실패 — seed-output.txt 참고")
        log(f"예열 {WARMUP_SECONDS}초(1 CPU, {WARMUP_USERS}명, 무거운 일 없음)")
        sampler.stage = "warmup"
        p = run_k6(env, f"{run_name}-rep{a.rep}-warmup", WARMUP_USERS, WARMUP_SECONDS, 15000, False)
        (out / "k6-warmup.log").write_text(k6_wait(p, WARMUP_SECONDS + 240))
        meta["warmup"] = k6_values(out / f"k6-{run_name}-rep{a.rep}-warmup.json")
        state = app_state(env)
        if not state.get("Running"):
            meta["stopped"] = f"예열 중 앱 종료(OOMKilled={state.get('OOMKilled')}, exit={state.get('ExitCode')})"
            raise RuntimeError(meta["stopped"])
        # 첫 실행은 예열에서 사진·장소 상세를 빼서, 사진 경로(이미지 디코딩·축소)의 JIT가 0.125 CPU 첫 단계에서 일어났다.
        # 사진 경로도 1 CPU에서 한 번 데운다(적은 인원·짧게). 이 예열의 결과는 판정에 쓰지 않는다.
        log(f"사진 경로 예열 {HEAVY_WARMUP_SECONDS}초(1 CPU, {HEAVY_WARMUP_USERS}명, 무거운 일 포함)")
        sampler.stage = "warmup-heavy"
        p = run_k6(env, f"{run_name}-rep{a.rep}-warmup-heavy", HEAVY_WARMUP_USERS, HEAVY_WARMUP_SECONDS, 16000, True)
        (out / "k6-warmup-heavy.log").write_text(k6_wait(p, HEAVY_WARMUP_SECONDS + 240))
        meta["warmup_heavy"] = k6_values(out / f"k6-{run_name}-rep{a.rep}-warmup-heavy.json")
        state = app_state(env)
        if not state.get("Running"):
            meta["stopped"] = f"사진 경로 예열 중 앱 종료(OOMKilled={state.get('OOMKilled')}, exit={state.get('ExitCode')})"
            raise RuntimeError(meta["stopped"])
        snapshot(env, out, "01a-after-warmup-1cpu")
        docker("update", "--cpus", "0.125", app_id(env))
        meta["cpus_after_warmup"] = docker("inspect", "-f", "{{.HostConfig.NanoCpus}}", app_id(env)).stdout.strip()
        sampler.stage = "idle"
        time.sleep(60)
        snapshot(env, out, "01-warm-idle")
        offset = 0
        for i, users in enumerate(STAGES):
            if time.time() + STAGE_SECONDS + 150 > a.deadline:
                meta["stopped"] = f"시간 상한으로 {users}명 전에 멈춤"
                break
            label = f"{run_name}-rep{a.rep}-u{users}"
            sampler.stage = label
            log(f"단계 {label} 시작")
            t0 = time.time()
            p = run_k6(env, label, users, STAGE_SECONDS, offset, True)
            offset += 37  # 단계마다 사용자 묶음을 조금 옮겨 같은 사람만 반복하지 않게
            time.sleep(SNAP_AT)
            snap = snapshot(env, out, f"{10 + i:02d}-load-u{users}") if app_state(env).get("Running") else None
            (out / f"k6-{label}.log").write_text(k6_wait(p, STAGE_SECONDS + 200))
            t1 = time.time()
            row = {"label": label, "users": users, "t0": t0, "t1": t1, **k6_values(out / f"k6-{label}.json")}
            state = app_state(env)
            row["app_running"] = bool(state.get("Running"))
            row["oom_killed"] = bool(state.get("OOMKilled"))
            row["exit_code"] = state.get("ExitCode")
            row["prom"] = prom_stage(t0, t1)
            if snap:
                row["rss"] = snap["status"].get("VmRSS")
                row["nmt_total_mib"] = snap["nmt"].get("Total", {}).get("committed_kb", 0) / 1024
                row["threads"] = snap["status"].get("Threads")
                row["exec_threads"] = snap.get("threads")
                row["nmt_thread_mib"] = snap["nmt"].get("Thread", {}).get("committed_kb", 0) / 1024
                row["cgroup_mib"] = snap["cgroup"].get("current", 0) / 1048576
                row["python"] = snap["python"]
            mem = [json.loads(l) for l in (out / "docker-stats.jsonl").read_text().splitlines() if l.strip()]
            mem = [m for m in mem if m["stage"] == label and m.get("mem_bytes")]
            row["container_mem_max_mib"] = max((m["mem_bytes"] for m in mem), default=0) / 1048576
            row["cpu_pct_avg"] = sum(m["cpu_pct"] for m in mem) / len(mem) if mem else None
            row["pids_max"] = max((m["pids"] for m in mem), default=0)
            total = row.get("requests") or 0
            bad = (row.get("c5xx") or 0) + (row.get("timeout") or 0)
            row["bad_ratio"] = bad / total if total else 1.0
            rows.append(row)
            (out / "stages.json").write_text(json.dumps(rows, ensure_ascii=False, indent=1))
            log(f"단계 {label}: 요청 {total}, 세션 {row.get('sessions')}, p95 {row.get('p95_ms')}, 5xx {row.get('c5xx')}, 503 {row.get('c503')},"
                f" 429 {row.get('c429')}, 응답없음 {row.get('timeout')}, SSE 유지 {row.get('sse_held')}, 앱 {'살아 있음' if row['app_running'] else '종료'},"
                f" 컨테이너 최대 {row['container_mem_max_mib']:.0f}MiB")
            if not row["app_running"]:
                meta["stopped"] = f"{users}명에서 앱 종료(OOMKilled={row['oom_killed']}, exit={row['exit_code']})"
                break
            if row["bad_ratio"] >= BREAK_RATIO:
                meta["stopped"] = f"{users}명에서 5xx+응답 없음 {row['bad_ratio']:.0%} — 이후 단계 생략"
                break
            sampler.stage = f"cooldown-after-u{users}"
            time.sleep(COOLDOWN)
        if app_state(env).get("Running"):
            snapshot(env, out, "99-after")
    except Exception as e:  # 실패도 기록하고 내린다. 앱 종료는 측정 결과(stopped)이지 도구 오류가 아니다.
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
        log(f"회차 {run_name}-{a.rep} 끝: {meta.get('stopped', '모든 단계 완료')} {meta.get('error', '')}")


if __name__ == "__main__":
    main()

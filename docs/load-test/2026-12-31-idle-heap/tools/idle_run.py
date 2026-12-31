"""부하 뒤 남는 처리기와 문장 캐시 줄이기(#733) Windows 한 대 실행 도구. 표준 라이브러리만.

  python idle_run.py one --cond base|both|pc|ps --kind m|s2 --out <레포 밖 폴더>
  python idle_run.py plan --out-root <레포 밖 폴더> [--from <번호>]     README 5절 차례를 처음(또는 그 번호)부터 이어서

조건(README 3절): base = 처리기 캐시 200·문장 캐시 256(지금 값), both = 32·64, pc = 32·256, ps = 200·64.
회차 m(M1·M2·S1): 띄우기 → 옵션·조건 확인 → 쉼 120초 → 히스토그램 idle → k6 50·100·150명(단계마다 오르는 10초 + 유지 240초)
  → 멈추고 180초 → 히스토그램 rest1 → k6 150명 한 단계(두 번째 몰림) → 멈추고 180초 → 히스토그램 rest2 → 내리기.
회차 s2: 띄우기 → 확인 → 쉼 120초 → 히스토그램 idle → k6 200명 180초 → 30초 뒤(살아 있으면) 히스토그램 after → 내리기.

부하 중에는 히스토그램도 힙 덤프도 뜨지 않는다. 히스토그램(GC.class_histogram)은 Full GC를 먼저 하므로 그 합이 Full GC 뒤 남은 힙이다.
health는 기록만 한다(#710 heap_run.health_watch 그대로). 앱 컨테이너가 꺼졌을 때만 k6를 멈추고 꺼짐으로 센다.
#710의 heap_run.py(띄우기·옵션 확인·k6·health·운영과 같은 15초 긁기)를 import해서 쓰고 고치지 않는다.
시험 서버·가짜 외부 API·시험 DB만 쓴다. 비밀값은 출력하지 않는다.
"""
import argparse
import json
import os
import subprocess
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
HEAP_TOOLS = BASE.parent / "2026-12-31-heap-retained" / "tools"
sys.path.insert(0, str(HEAP_TOOLS))
import heap_run as hr  # noqa: E402  #710 도구(고치지 않음)

OVERRIDE = HERE / "compose.idle.yml"
_prev_compose = hr.compose_cmd
CONDS = {"base": (200, 256), "both": (32, 64), "pc": (32, 256), "ps": (200, 64)}
M_STAGES = "50:240,100:240,150:240"
SURGE2 = "150:240"
S2_STAGES = "200:180"
REST_S = 180
# README 5절 차례(재기 전에 고정). 응답 시간 회차(m)를 먼저 모두 돌고 200명 회차(s2)는 뒤에 따로 돈다.
PLAN = [("m", "base"), ("m", "both"), ("m", "pc"), ("m", "both"), ("m", "base"), ("m", "ps"), ("m", "base"), ("m", "both"),
        ("m", "both"), ("m", "base"),
        ("s2", "base"), ("s2", "both"), ("s2", "both"), ("s2", "base"), ("s2", "base"), ("s2", "both"), ("s2", "both"), ("s2", "base")]


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


hr.compose_cmd = compose_cmd
hr.sa.compose_cmd = compose_cmd
hr.sa.h.compose_cmd = compose_cmd
hr.sa.t16.compose_cmd = compose_cmd


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [idle_run] {msg}", flush=True)


def cpu_watch(out, stop):
    """앱 컨테이너 cgroup의 누적 CPU 시간(usage_usec)을 2초마다. 단계별 앱 CPU(코어)와 요청당 CPU를 여기서 낸다."""
    with open(out / "cpu.jsonl", "a", encoding="utf-8") as f:
        while not stop.is_set():
            r = hr.run(["docker", "exec", hr.APP, "sh", "-c", "grep -E '^(usage_usec|nr_throttled|throttled_usec) ' /sys/fs/cgroup/cpu.stat"],
                       timeout=20)
            row = {"t": round(time.time(), 2)}
            for line in (r.stdout or "").splitlines():
                k, _, v = line.partition(" ")
                if v.strip().isdigit():
                    row[k] = int(v)
            if len(row) > 1:
                f.write(json.dumps(row) + "\n")
                f.flush()
            stop.wait(2)


def histo_point(out, pid, label):
    """히스토그램 하나(Full GC 뒤 살아 있는 객체). 합, Http11Processor·CachedQuery·PgConnection 개수를 histos.jsonl에 남긴다."""
    t0 = time.time()
    h = hr.run(["docker", "exec", hr.APP, "jcmd", pid, "GC.class_histogram"], timeout=600)
    t1 = time.time()
    d = out / "histo"
    d.mkdir(exist_ok=True)
    (d / f"histo-{label}.txt").write_text(h.stdout or "", encoding="utf-8")
    counts, total = {}, None
    want = {"org.apache.coyote.http11.Http11Processor": "http11_processor", "org.postgresql.core.CachedQuery": "cached_query",
            "org.postgresql.jdbc.PgConnection": "pg_connection", "org.apache.tomcat.util.net.NioEndpoint$NioSocketWrapper": "nio_socket_wrapper",
            "org.springframework.web.servlet.mvc.method.annotation.SseEmitter": "sse_emitter"}
    for line in (h.stdout or "").splitlines():
        p = line.split()
        if len(p) >= 4 and p[0].endswith(":") and p[3] in want:
            counts[want[p[3]]] = int(p[1])
        elif len(p) >= 3 and p[0] == "Total":
            total = int(p[2])
    row = {"label": label, "t0": round(t0, 3), "t1": round(t1, 3), "rc": h.returncode, "total_bytes": total,
           "total_mib": round(total / 1048576, 2) if total else None, **counts}
    with open(out / "histos.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps(row) + "\n")
    say(f"히스토그램 {label}: {row.get('total_mib')}MiB, 처리기 {counts.get('http11_processor', 0)}, CachedQuery {counts.get('cached_query', 0)}")
    return row


def app_env(out):
    """앱 컨테이너가 받은 두 환경 변수(조건 확인). 다른 환경 변수는 읽지 않는다."""
    got = {}
    for k in ("SERVER_TOMCAT_PROCESSOR_CACHE", "APP_PG_STATEMENT_CACHE_QUERIES"):
        got[k] = (hr.run(["docker", "exec", hr.APP, "printenv", k], timeout=30).stdout or "").strip()
    (out / "app-env.json").write_text(json.dumps(got), encoding="utf-8")
    return got


def wait_until(t, abort):
    while time.time() < t:
        if abort.is_set():
            return False
        time.sleep(0.5)
    return True


def cmd_one(a):
    out = Path(a.out).resolve()
    server = out / "server"
    out.mkdir(parents=True, exist_ok=True)
    pc, ps = CONDS[a.cond]
    os.environ["IDLE_PROCESSOR_CACHE"] = str(pc)
    os.environ["IDLE_PG_STATEMENT_CACHE"] = str(ps)
    hr.set_env(a.cpus)
    os.environ["HEAP_PROD_SCRAPE"] = "1"  # 시험 Prometheus 긁기를 운영과 같은 15초로, sampler는 띄우지 않는다(#710 r4-ps와 같음)
    say(f"띄우기: {a.kind} {a.cond}(처리기 캐시 {pc}, 문장 캐시 {ps}), 앱 CPU {a.cpus}")
    started = False
    for attempt in range(1, 4):
        try:
            hr.sa.cmd_up(argparse.Namespace(limits="relaxed", db_latency_ms=31, bind_ip="127.0.0.1", out=str(server), smoke=False))
            started = True
            break
        except SystemExit as e:
            say(f"띄우기 실패({attempt}): {e}")
            try:
                hr.sa.cmd_down(argparse.Namespace())
            except Exception as e2:  # noqa: BLE001
                say(f"내리기 실패: {e2!r}")
            time.sleep(90)
    if not started:
        (out / "SKIPPED.txt").write_text("up 3번 실패\n", encoding="utf-8")
        return None
    got = hr.verify(a.cpus, out)
    env = app_env(out)
    env_ok = env.get("SERVER_TOMCAT_PROCESSOR_CACHE") == str(pc) and env.get("APP_PG_STATEMENT_CACHE_QUERIES") == str(ps)
    jar = hr.run(["docker", "exec", hr.APP, "sh", "-c", 'sha256sum "$APP_JAR_PATH"'], timeout=60).stdout.split()
    meta = {"kind": a.kind, "cond": a.cond, "processor_cache": pc, "pg_statement_cache": ps, "app_env": env, "app_env_ok": env_ok,
            "app_cpus": a.cpus, "app_cpuset": hr.APP_CPUSET, "other_cpuset": hr.OTHER_CPUSET, "k6_cpuset": hr.K6_CPUSET,
            "stages": M_STAGES if a.kind == "m" else S2_STAGES, "surge2": SURGE2 if a.kind == "m" else None, "rest_s": REST_S,
            "idle_wait_s": hr.IDLE_WAIT_S, "prod_scrape": True, "verify": got, "jar_sha256_16": jar[0][:16] if jar else None,
            "jar_commit": hr.run(["git", "-C", str(hr.sa.t16.REPO), "rev-parse", "--short", "HEAD"]).stdout.strip(),
            "host_before": hr.sa.t16.host(), "fake_mode": "real", "seed": 712}

    def save_meta():
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")

    save_meta()
    if not got["ok"] or not env_ok:
        say(f"!!! 옵션이나 조건이 정한 것과 다름: {got} {env}")
        hr.sr.cmd_down(argparse.Namespace())
        raise SystemExit("옵션·조건 확인 실패")
    if hr.sa.check_egress(server):
        hr.sr.cmd_down(argparse.Namespace())
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    try:
        with hr.urllib.request.urlopen("http://127.0.0.1:19390/api/v1/status/config", timeout=10) as r:
            yml = json.loads(r.read().decode())["data"]["yaml"]
        meta["prom_app_interval"] = hr.re.search(r"job_name: t89-app\n(?:.*\n){0,3}?\s*scrape_interval: (\S+)", yml).group(1)
    except Exception as e:  # noqa: BLE001
        meta["prom_app_interval"] = f"확인 실패 {e!r}"
    save_meta()
    if meta["prom_app_interval"] != "15s":
        hr.sr.cmd_down(argparse.Namespace())
        raise SystemExit(f"Prometheus 긁기 간격 확인 실패: {meta['prom_app_interval']}")
    say(f"확인: 힙 {got['max_heap_mib']}MiB, CPU {got['nano_cpus'] / 1e9} cpuset {got['cpuset']}, 조건 {env}, 긁기 15s")

    stop, abort = threading.Event(), threading.Event()
    pid = got["pid"]
    threading.Thread(target=hr.rss_watch, args=(out, pid, stop), daemon=True).start()
    threading.Thread(target=hr.health_watch, args=(out, stop, abort), daemon=True).start()
    threading.Thread(target=cpu_watch, args=(out, stop), daemon=True).start()
    time.sleep(hr.IDLE_WAIT_S)
    histo_point(out, pid, "idle")
    k6 = []
    if a.kind == "m":
        plan = [("load1", M_STAGES, "rest1"), ("load2", SURGE2, "rest2")]
    else:
        plan = [("s2", S2_STAGES, None)]
    for name, stages, after in plan:
        if abort.is_set() or not hr.app_state().get("running"):
            break
        t0, t1 = hr.run_k6(out, name, stages, abort)
        k6.append({"name": name, "stages": stages, "t0": t0, "t1": t1})
        meta["k6"] = k6
        save_meta()
        wait = REST_S if after else 30
        if not wait_until(t1 + wait, abort):
            break
        if hr.app_state().get("running"):
            histo_point(out, pid, after or "after")
    meta.update({"app_after": hr.app_state(), "crashed": (out / "CRASH.txt").exists(), "host_after": hr.sa.t16.host()})
    tail = hr.run(["docker", "logs", "--tail", "60", hr.APP], timeout=60)
    meta["oom_lines"] = [x for x in ((tail.stdout or "") + (tail.stderr or "")).splitlines() if "OutOfMemoryError" in x][-3:]
    stop.set()
    save_meta()
    hr.sr.cmd_down(argparse.Namespace())
    egress = hr.sa.egress_summary(server) or {}
    meta["egress_attempts"] = egress.get("egress_attempts")
    save_meta()
    say(f"회차 끝: {out.name} 꺼짐 {meta['crashed']}")
    if egress.get("egress_attempts"):
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    return out


def cmd_plan(a):
    root = Path(a.out_root).resolve()
    root.mkdir(parents=True, exist_ok=True)
    for i, (kind, cond) in enumerate(PLAN, start=1):
        if i < a.from_:
            continue
        out = root / f"{i:02d}-{kind}-{cond}"
        if (out / "meta.json").exists() and json.loads((out / "meta.json").read_text(encoding="utf-8")).get("egress_attempts") is not None:
            say(f"{out.name} 이미 끝남, 건너뜀")
            continue
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "n": i, "kind": kind, "cond": cond, "event": "start"}) + "\n")
        cmd_one(argparse.Namespace(cond=cond, kind=kind, out=str(out), cpus=a.cpus))
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "n": i, "kind": kind, "cond": cond, "event": "end"}) + "\n")
        time.sleep(30)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    o = sub.add_parser("one")
    o.add_argument("--cond", choices=list(CONDS), required=True)
    o.add_argument("--kind", choices=["m", "s2"], required=True)
    o.add_argument("--out", required=True)
    o.add_argument("--cpus", default="0.35")
    pl = sub.add_parser("plan")
    pl.add_argument("--out-root", required=True)
    pl.add_argument("--from", dest="from_", type=int, default=1)
    pl.add_argument("--cpus", default="0.35")
    a = p.parse_args()
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    {"one": cmd_one, "plan": cmd_plan}[a.cmd](a)


if __name__ == "__main__":
    main()

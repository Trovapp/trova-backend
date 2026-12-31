"""힙에 남는 것 찾기(#710) Windows 한 대 실행 도구. 표준 라이브러리만.

  python heap_run.py one --out <레포 밖 폴더> [--cpus 0.35] [--stages 50:240,100:240,150:240] [--dump-at 180] [--no-load-dumps]
  python heap_run.py dump --out <폴더> --label <이름>     띄워 둔 앱에서 히스토그램 + 힙 덤프 하나(도구 확인용)

회차 하나: 띄우기 → 옵션 확인 → 쉼 120초 → idle 덤프 → k6(단계마다 유지 dump-at초에 덤프) → 끝나고 30초·180초 덤프 → 내리기.
덤프는 컨테이너 /tmp에 쓰고 --out 폴더(레포 밖)로 꺼낸 뒤 컨테이너 안 파일을 지운다. 덤프를 레포에 두지 않는다.

출처: 띄우기·옵션 확인·k6·health 부분은 #730 브랜치(origin/perf/#730-gc-young-old-ratio)의
docs/load-test/2026-12-31-gc-young-old/tools/gc_run.py에서 옮겨 덤프에 맞게 고쳤다(그 PR은 병합 전이라 import하지 않는다).
지난 시험의 server_real.py(그리고 그것이 부르는 server_all·T16·T89 도구)와 mix_seeded.js는 고치지 않고 import·경로로 부른다.
시험 서버·가짜 외부 API·시험 DB만 쓴다. 비밀값(시험 전용 공개 값 포함)은 출력하지 않는다.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
LT = BASE.parent  # docs/load-test
REAL = LT / "2026-12-30-real-external-latency" / "tools"
sys.path.insert(0, str(REAL))
import server_real as sr  # noqa: E402  지난 시험 도구(고치지 않음)

sa = sr.sa
OVERRIDE = HERE / "compose.heap.yml"
_prev_compose = sr.compose_cmd
APP = "trova-t89-app-1"
NETWORK = "trova-t89_backend"
K6_IMAGE = "grafana/k6:2.2.0"
K6_NAME = "trova-710-k6"
APP_CPUSET = "2-3"
OTHER_CPUSET = "4-7,16-21"
K6_CPUSET = "8-15"
STAGES = "50:240,100:240,150:240"
IDLE_WAIT_S = 120
AFTER_STOP = (30, 180)


PRODSCRAPE = HERE / "compose.prodscrape.yml"


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    i = cmd.index("-p")
    extra = ["-f", str(PRODSCRAPE)] if os.environ.get("HEAP_PROD_SCRAPE") == "1" else []
    return cmd[:i] + ["-f", str(OVERRIDE)] + extra + cmd[i:]


sa.compose_cmd = compose_cmd
sa.h.compose_cmd = compose_cmd
sa.t16.compose_cmd = compose_cmd
sa.t16.MIN_AVAIL_MB = 6000  # #730과 같은 값(그 README 7절). 측정 중 기준 4500MB는 그대로.


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [heap_run] {msg}", flush=True)


def run(cmd, check=False, timeout=120, input=None):
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout, input=input)
    if check and r.returncode != 0:
        raise SystemExit(f"명령 실패({r.returncode}): {' '.join(cmd[:4])} ... {(r.stderr or '')[-300:]}")
    return r


def set_env(cpus):
    os.environ["HEAP_APP_CPUS"] = str(cpus)
    os.environ["HEAP_APP_CPUSET"] = APP_CPUSET
    os.environ["HEAP_OTHER_CPUSET"] = OTHER_CPUSET
    os.environ["APP_HEAP"] = "144m"  # 운영 값
    sr.set_mode("real", 712)


def java_pid():
    r = run(["docker", "exec", APP, "jcmd", "-l"], timeout=60)
    for line in (r.stdout or "").splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1].endswith(".jar"):
            return parts[0]
    return "1"


def app_state():
    r = run(["docker", "inspect", "-f", "{{.State.Running}} {{.State.ExitCode}} {{.State.OOMKilled}} {{.RestartCount}} {{.State.StartedAt}}",
             APP], timeout=30)
    p = (r.stdout or "").split()
    return {"running": p[0] == "true", "exit_code": p[1], "oom_killed": p[2], "restarts": p[3], "started_at": p[4]} if len(p) >= 5 else {}


def verify(cpus, out):
    """띄운 앱의 옵션(VM.flags)과 CPU 묶음이 운영 옵션·정한 몫과 같은지. 다르면 멈춘다."""
    pid = java_pid()
    flags = run(["docker", "exec", APP, "jcmd", pid, "VM.flags"], timeout=60).stdout or ""
    (out / "vm-flags.txt").write_text(flags, encoding="utf-8")
    ins = run(["docker", "inspect", "-f", "{{.HostConfig.NanoCpus}} {{.HostConfig.CpusetCpus}} {{.HostConfig.Memory}}", APP]).stdout.split()
    mh = re.search(r"MaxHeapSize=(\d+)", flags)
    mn = re.search(r"MaxNewSize=(\d+)", flags)
    got = {"pid": pid, "max_heap_mib": round(int(mh.group(1)) / 1048576, 1) if mh else None,
           "max_new_mib": round(int(mn.group(1)) / 1048576, 1) if mn else None,
           "serial": "+UseSerialGC" in flags, "nmt": "NativeMemoryTracking" in flags and "NativeMemoryTracking=off" not in flags,
           "tiered_c1": "TieredStopAtLevel=1" in flags, "code_cache_80m": "ReservedCodeCacheSize=83886080" in flags,
           "metaspace_256m": "MaxMetaspaceSize=268435456" in flags, "xss_256k": "ThreadStackSize=256" in flags,
           "nano_cpus": int(ins[0]) if ins else None, "cpuset": ins[1] if len(ins) > 1 else None,
           "mem_limit": int(ins[2]) if len(ins) > 2 else None}
    ok = (got["serial"] and not got["nmt"] and got["max_heap_mib"] == 144 and got["tiered_c1"] and got["code_cache_80m"]
          and got["metaspace_256m"] and got["xss_256k"] and got["nano_cpus"] == int(float(cpus) * 1e9) and got["cpuset"] == APP_CPUSET)
    got["ok"] = bool(ok)
    return got


def rss_watch(out, pid, stop):
    with open(out / "rss.jsonl", "a", encoding="utf-8") as f:
        while not stop.is_set():
            row = {"t": round(time.time(), 1)}
            r = run(["docker", "exec", APP, "sh", "-c", f"grep -E 'VmRSS|VmHWM|Threads' /proc/{pid}/status"], timeout=20)
            for line in (r.stdout or "").splitlines():
                key, _, val = line.partition(":")
                row[key.strip()] = int(val.split()[0]) if val.split() and val.split()[0].isdigit() else val.strip()
            f.write(json.dumps(row) + "\n")
            f.flush()
            stop.wait(2)


def dump_point(out, pid, label, lock):
    """히스토그램(정확한 종류별 크기) 다음 힙 덤프(살아 있는 객체만). 둘 다 Full GC를 먼저 한다. 시각을 dumps.jsonl에 남긴다."""
    with lock:
        dumps = out / "dumps"
        dumps.mkdir(exist_ok=True)
        t0 = time.time()
        h = run(["docker", "exec", APP, "jcmd", pid, "GC.class_histogram"], timeout=600)
        t1 = time.time()
        (dumps / f"histo-{label}.txt").write_text(h.stdout or "", encoding="utf-8")
        inside = f"/tmp/heap-{label}.hprof"
        run(["docker", "exec", APP, "rm", "-f", inside], timeout=60)
        d = run(["docker", "exec", APP, "jcmd", pid, "GC.heap_dump", inside], timeout=900)
        t2 = time.time()
        cp = run(["docker", "cp", f"{APP}:{inside}", str(dumps / f"heap-{label}.hprof")], timeout=900)
        run(["docker", "exec", APP, "rm", "-f", inside], timeout=60)
        row = {"label": label, "histo_t0": round(t0, 3), "histo_t1": round(t1, 3), "dump_t1": round(t2, 3), "copied_t": round(time.time(), 3),
               "histo_rc": h.returncode, "dump_rc": d.returncode, "dump_out": (d.stdout or "").strip()[-200:], "cp_rc": cp.returncode,
               "dump_bytes": (dumps / f"heap-{label}.hprof").stat().st_size if (dumps / f"heap-{label}.hprof").exists() else None}
        with open(out / "dumps.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps(row) + "\n")
        say(f"덤프 {label}: 히스토그램 {t1 - t0:.1f}초, 덤프 {t2 - t1:.1f}초, {row['dump_bytes']}바이트")
        return row


def run_k6(out, label, stages, stop_flag):
    run(["docker", "rm", "-f", K6_NAME])
    env = ["-e", "BASE=http://app:8080", "-e", f"LABEL={label}", "-e", f"RUN_ID={int(time.time())}", "-e", "SEED=712", "-e", "MODE=mix",
           "-e", f"STAGES={stages}", "-e", "TEST_JWT_SECRET"]
    cmd = ["docker", "run", "--name", K6_NAME, "--network", NETWORK, "--cpuset-cpus", K6_CPUSET, *env,
           "-v", f"{sa.h.posix(LT)}:/lt:ro", K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json",
           "/lt/2026-12-30-real-external-latency/tools/mix_seeded.js"]
    total = sum(10 + int(s.split(":")[1]) for s in stages.split(","))
    t0 = time.time()
    with open(out / f"k6-{label}.log", "w", encoding="utf-8") as logf:
        p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env=dict(os.environ, TEST_JWT_SECRET=sa.test_jwt_secret()))
        while p.poll() is None:
            if stop_flag.is_set():
                run(["docker", "kill", K6_NAME])
            time.sleep(2)
            if time.time() - t0 > total + 300:
                run(["docker", "kill", K6_NAME])
    t1 = time.time()
    run(["docker", "cp", f"{K6_NAME}:/tmp/points-{label}.json", str(out / f"points-{label}.json")], timeout=600)
    run(["docker", "rm", "-f", K6_NAME])
    return t0, t1


def health_watch(out, stop, abort):
    """health는 기록만 한다(부하를 끊지 않는다). 앱 컨테이너가 꺼지면 CRASH.txt를 남기고 k6를 멈춘다."""
    fails = 0
    with open(out / "health.jsonl", "a", encoding="utf-8") as hf:
        while not stop.wait(5):
            ok = False
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{sa.h.APP_PORT}/actuator/health", timeout=5) as r:
                    ok = r.status == 200
            except Exception:
                ok = False
            fails = 0 if ok else fails + 1
            hf.write(json.dumps({"t": round(time.time(), 1), "ok": ok, "fails_in_row": fails}) + "\n")
            hf.flush()
            if not ok:
                st = app_state()
                if st and not st.get("running"):
                    if not (out / "CRASH.txt").exists():
                        (out / "CRASH.txt").write_text(f"{time.time():.1f} 앱 꺼짐 {json.dumps(st)}\n", encoding="utf-8")
                    abort.set()


def stage_dump_times(stages, dump_at):
    """k6 시작 기준 단계별 덤프 시각(초). 단계마다 오르는 10초 뒤 유지 dump_at초째."""
    out, cum = [], 0
    for s in stages.split(","):
        users, secs = map(int, s.split(":"))
        out.append((f"u{users}", cum + 10 + min(dump_at, secs - 1)))
        cum += 10 + secs
    return out


def cmd_one(a):
    out = Path(a.out).resolve()
    server = out / "server"
    out.mkdir(parents=True, exist_ok=True)
    set_env(a.cpus)
    os.environ["HEAP_PROD_SCRAPE"] = "1" if a.prod_scrape else "0"
    say(f"띄우기: 앱 CPU {a.cpus}, 결과 {out}")
    started = False
    for attempt in range(1, 4):
        try:
            sa.cmd_up(argparse.Namespace(limits="relaxed", db_latency_ms=31, bind_ip="127.0.0.1", out=str(server), smoke=False))
            started = True
            break
        except SystemExit as e:
            say(f"띄우기 실패({attempt}): {e}")
            try:
                sa.cmd_down(argparse.Namespace())
            except Exception as e2:  # noqa: BLE001
                say(f"내리기 실패: {e2!r}")
            time.sleep(90)
    if not started:
        (out / "SKIPPED.txt").write_text("up 3번 실패\n", encoding="utf-8")
        return None
    got = verify(a.cpus, out)
    jar = run(["docker", "exec", APP, "sh", "-c", 'sha256sum "$APP_JAR_PATH"'], timeout=60).stdout.split()
    meta = {"app_cpus": a.cpus, "app_cpuset": APP_CPUSET, "other_cpuset": OTHER_CPUSET, "k6_cpuset": K6_CPUSET, "stages": a.stages,
            "dump_at": a.dump_at, "no_load_dumps": bool(a.no_load_dumps), "prod_scrape": bool(a.prod_scrape), "idle_wait_s": IDLE_WAIT_S, "after_stop_s": list(AFTER_STOP), "verify": got,
            "jar_sha256_16": jar[0][:16] if jar else None,
            "jar_commit": run(["git", "-C", str(sa.t16.REPO), "rev-parse", "--short", "HEAD"]).stdout.strip(),
            "host_before": sa.t16.host(), "fake_mode": "real", "seed": 712}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    if not got["ok"]:
        say(f"!!! 옵션이 정한 것과 다름: {got}")
        sr.cmd_down(argparse.Namespace())
        raise SystemExit("옵션 확인 실패")
    if sa.check_egress(server):
        sr.cmd_down(argparse.Namespace())
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    say(f"확인: 힙 {got['max_heap_mib']}MiB, MaxNewSize {got['max_new_mib']}MiB, CPU {got['nano_cpus'] / 1e9} cpuset {got['cpuset']}")
    if a.prod_scrape:
        try:
            with urllib.request.urlopen("http://127.0.0.1:19390/api/v1/status/config", timeout=10) as r:
                yml = json.loads(r.read().decode())["data"]["yaml"]
            meta["prom_app_interval"] = re.search(r"job_name: t89-app\n(?:.*\n){0,3}?\s*scrape_interval: (\S+)", yml).group(1)
        except Exception as e:  # noqa: BLE001
            meta["prom_app_interval"] = f"확인 실패 {e!r}"
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
        if meta["prom_app_interval"] != "15s":
            sr.cmd_down(argparse.Namespace())
            raise SystemExit(f"Prometheus 긁기 간격 확인 실패: {meta['prom_app_interval']}")
        sampler = None  # 지난 sampler는 2초마다 /actuator/prometheus를 긁는다. 운영 모양 회차에서는 띄우지 않는다
    else:
        sampler = subprocess.Popen([sys.executable, str(REAL / "server_real.py"), "sampler"], stdout=open(server / "sampler.log", "a"),
                               stderr=subprocess.STDOUT, env=dict(os.environ))
    stop, abort, lock = threading.Event(), threading.Event(), threading.Lock()
    pid = got["pid"]
    threading.Thread(target=rss_watch, args=(out, pid, stop), daemon=True).start()
    threading.Thread(target=health_watch, args=(out, stop, abort), daemon=True).start()
    say(f"쉼 {IDLE_WAIT_S}초")
    time.sleep(IDLE_WAIT_S)
    dump_point(out, pid, "idle", lock)

    # k6 시작 뒤 정한 시각에 덤프(k6가 첫 요청을 보내는 시각과 몇 초 어긋날 수 있다. 분석은 dumps.jsonl의 실제 시각을 쓴다).
    k6_start = {}

    def dumper():
        if a.no_load_dumps:
            return
        while "t" not in k6_start:
            time.sleep(0.2)
        for label, at in stage_dump_times(a.stages, a.dump_at):
            while time.time() < k6_start["t"] + at:
                if abort.is_set() or k6_start.get("done"):
                    return
                time.sleep(0.5)
            if not app_state().get("running"):
                return
            dump_point(out, pid, label, lock)

    th = threading.Thread(target=dumper, daemon=True)
    th.start()
    label = f"heap-{out.name}"
    k6_start["t"] = time.time()
    t0, t1 = run_k6(out, label, a.stages, abort)
    k6_start["done"] = True
    th.join(timeout=900)
    for s in AFTER_STOP:
        wait = t1 + s - time.time()
        if wait > 0:
            time.sleep(wait)
        if app_state().get("running"):
            dump_point(out, pid, f"stop{s}", lock)
    meta.update({"k6_t0": t0, "k6_t1": t1, "app_after": app_state(), "crashed": (out / "CRASH.txt").exists(), "host_after": sa.t16.host()})
    tail = run(["docker", "logs", "--tail", "40", APP], timeout=60)
    meta["oom_lines"] = [x for x in ((tail.stdout or "") + (tail.stderr or "")).splitlines() if "OutOfMemoryError" in x][-3:]
    stop.set()
    if sampler:
        sa.stop_tree(sampler)
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    sr.cmd_down(argparse.Namespace())
    egress = sa.egress_summary(server) or {}
    meta["egress_attempts"] = egress.get("egress_attempts")
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    say(f"회차 끝: {out}")
    if egress.get("egress_attempts"):
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    return out


def cmd_dump(a):
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    dump_point(out, java_pid(), a.label, threading.Lock())


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    o = sub.add_parser("one")
    o.add_argument("--cpus", default="0.35")
    o.add_argument("--out", required=True)
    o.add_argument("--stages", default=STAGES)
    o.add_argument("--dump-at", type=int, default=180)
    o.add_argument("--prod-scrape", action="store_true", help="시험 Prometheus 긁기 15초(운영과 같음), sampler 끔")
    o.add_argument("--no-load-dumps", action="store_true", help="부하 중 덤프 없이(쉼·멈춘 뒤만). S1 회차: 덤프로 멈춘 구간이 꺼짐에 끼지 않게")
    d = sub.add_parser("dump")
    d.add_argument("--out", required=True)
    d.add_argument("--label", required=True)
    a = p.parse_args()
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    {"one": cmd_one, "dump": cmd_dump}[a.cmd](a)


if __name__ == "__main__":
    main()

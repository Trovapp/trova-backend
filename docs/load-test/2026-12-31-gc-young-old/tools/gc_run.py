"""부하 때 이어지는 Full GC 줄이기(#730) Windows 한 대 실행 도구. 표준 라이브러리만.
지난 시험의 server_real.py(그리고 그것이 부르는 server_all·T16·T89 도구)와 mix_seeded.js를 import·경로로 부르고 고치지 않는다.
compose에 compose.gc.yml 한 겹만 더 덮는다.

  python gc_run.py one --cond y24 --cpus 0.5 --out <폴더> [--stages 50:150,...]   회차 하나: 띄우기 → 기록 → k6 → 내리기 → 분석
  python gc_run.py matrix --plan <plan.json> --root <폴더>                         정한 순서대로 여러 회차(사람 손 없이)
  python gc_run.py flags                                                           조건마다 시작할 때의 칸 크기(PrintFlagsFinal, 부하 없음)

조건 이름: y48 = 지금(옵션 없음, MaxNewSize 48MiB는 힙 144MiB의 1/3로 JVM이 정한 값), y32·y24·y16 = -XX:MaxNewSize=<n>m,
          x24 = -Xmn24m(NewSize도 고정, 비교용), h160 = 힙 160MiB(원인 가르기용, 운영 후보 아님).
시험 서버·가짜 외부 API·시험 DB만 쓴다. 운영 서버·운영 DB·실제 외부 API는 쓰지 않는다. 비밀값(시험 전용 공개 값 포함)은 출력하지 않는다.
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
import server_real as sr  # noqa: E402  지난 시험 도구(고치지 않음). import하면 server_all·T16·T89도 따라온다.

sa = sr.sa
OVERRIDE = HERE / "compose.gc.yml"
_prev_compose = sr.compose_cmd
APP = "trova-t89-app-1"
NETWORK = "trova-t89_backend"
K6_IMAGE = "grafana/k6:2.2.0"
K6_NAME = "trova-730-k6"
APP_CPUSET = "2-3"
OTHER_CPUSET = "4-7,16-21"
K6_CPUSET = "8-15"
STAGES = "50:150,100:150,150:150,75:90,200:120"  # M1·M2(50·100·150), S1(150 → 75), S2(200). 단계마다 오르는 10초가 더해진다
CONDS = {
    "y48": {"opts": "", "heap": "144m", "max_new_mib": 48},
    "y32": {"opts": "-XX:MaxNewSize=32m", "heap": "144m", "max_new_mib": 32},
    "y24": {"opts": "-XX:MaxNewSize=24m", "heap": "144m", "max_new_mib": 24},
    "y16": {"opts": "-XX:MaxNewSize=16m", "heap": "144m", "max_new_mib": 16},
    "x24": {"opts": "-Xmn24m", "heap": "144m", "max_new_mib": 24},
    "h160": {"opts": "", "heap": "160m", "max_new_mib": 53},
    "h160y24": {"opts": "-XX:MaxNewSize=24m", "heap": "160m", "max_new_mib": 24},
}


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


sa.compose_cmd = compose_cmd
sa.h.compose_cmd = compose_cmd
sa.t16.compose_cmd = compose_cmd
# 띄우기 전 호스트 남은 메모리 조건. T16 기본 8000MB는 그 시험에서 코디네이터와 정한 값이다. 이 컴퓨터는 이 시험과 상관없는 프로그램이
# 약 1GB를 쓰고 있어 내린 직후 7.5GB 근처라, 이 시험은 6000MB로 둔다. 측정 중 기준(4500MB, host.jsonl의 ok)은 그대로다.
sa.t16.MIN_AVAIL_MB = 6000


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [gc_run] {msg}", flush=True)


def run(cmd, check=False, timeout=120, input=None):
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout, input=input)
    if check and r.returncode != 0:
        raise SystemExit(f"명령 실패({r.returncode}): {' '.join(cmd[:4])} ... {(r.stderr or '')[-300:]}")
    return r


def set_cond(cond, cpus):
    c = CONDS[cond]
    os.environ["GC_YOUNG_OPTS"] = c["opts"]
    os.environ["GC_APP_CPUS"] = str(cpus)
    os.environ["GC_APP_CPUSET"] = APP_CPUSET
    os.environ["GC_OTHER_CPUSET"] = OTHER_CPUSET
    # T89 configs/a.env의 APP_HEAP보다 이 값이 이긴다(harness가 os.environ을 compose에 넘긴다). 144m이 운영 값이다.
    os.environ["APP_HEAP"] = c["heap"]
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


def verify(cond, cpus, out):
    """띄운 앱의 실제 옵션(VM.flags)과 CPU 묶음(docker inspect)이 조건과 같은지. 다르면 멈춘다."""
    pid = java_pid()
    flags = run(["docker", "exec", APP, "jcmd", pid, "VM.flags"], timeout=60).stdout or ""
    (out / "vm-flags.txt").write_text(flags, encoding="utf-8")
    ins = run(["docker", "inspect", "-f", "{{.HostConfig.NanoCpus}} {{.HostConfig.CpusetCpus}} {{.HostConfig.Memory}}", APP]).stdout.split()
    m = re.search(r"MaxNewSize=(\d+)", flags)
    mh = re.search(r"MaxHeapSize=(\d+)", flags)
    got = {"pid": pid, "max_new_mib": round(int(m.group(1)) / 1048576, 1) if m else None,
           "max_heap_mib": round(int(mh.group(1)) / 1048576, 1) if mh else None,
           "serial": "+UseSerialGC" in flags, "nmt": "NativeMemoryTracking=summary" in flags,
           "nano_cpus": int(ins[0]) if ins else None, "cpuset": ins[1] if len(ins) > 1 else None,
           "mem_limit": int(ins[2]) if len(ins) > 2 else None}
    want = CONDS[cond]
    ok = (got["serial"] and got["nmt"] and got["max_new_mib"] is not None and abs(got["max_new_mib"] - want["max_new_mib"]) < 1.5
          and got["max_heap_mib"] == int(want["heap"].rstrip("m")) and got["nano_cpus"] == int(float(cpus) * 1e9)
          and got["cpuset"] == APP_CPUSET)
    got["ok"] = bool(ok)
    return got


def rss_watch(out, pid, stop):
    """2초마다 java VmRSS, 60초마다 NMT summary(힙 committed, NMT 합)를 rss.jsonl에 남긴다."""
    k = 0
    with open(out / "rss.jsonl", "a", encoding="utf-8") as f:
        while not stop.is_set():
            row = {"t": round(time.time(), 1)}
            r = run(["docker", "exec", APP, "sh", "-c", f"grep -E 'VmRSS|VmHWM|Threads' /proc/{pid}/status"], timeout=20)
            for line in (r.stdout or "").splitlines():
                key, _, val = line.partition(":")
                row[key.strip()] = int(val.split()[0]) if val.split() and val.split()[0].isdigit() else val.strip()
            if k % 30 == 0:
                n = run(["docker", "exec", APP, "jcmd", pid, "VM.native_memory", "summary"], timeout=60).stdout or ""
                mt = re.search(r"Total: reserved=(\d+)KB, committed=(\d+)KB", n)
                mh = re.search(r"Java Heap \(reserved=(\d+)KB, committed=(\d+)KB\)", n)
                if mt:
                    row["nmt_committed_kb"] = int(mt.group(2))
                if mh:
                    row["heap_committed_kb"] = int(mh.group(2))
            f.write(json.dumps(row) + "\n")
            f.flush()
            k += 1
            stop.wait(2)


def test_secret():
    return sa.test_jwt_secret()


def run_k6(out, label, stages, stop_flag):
    run(["docker", "rm", "-f", K6_NAME])
    env = ["-e", "BASE=http://app:8080", "-e", f"LABEL={label}", "-e", f"RUN_ID={int(time.time())}", "-e", "SEED=712", "-e", "MODE=mix",
           "-e", f"STAGES={stages}", "-e", "TEST_JWT_SECRET"]
    cmd = ["docker", "run", "--name", K6_NAME, "--network", NETWORK, "--cpuset-cpus", K6_CPUSET, *env,
           "-v", f"{sa.h.posix(LT)}:/lt:ro", K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json",
           "/lt/2026-12-30-real-external-latency/tools/mix_seeded.js"]
    total = sum(10 + int(s.split(":")[1]) for s in stages.split(","))
    t0 = time.time()
    # k6 경고(요청 시간 초과 등)가 많으면 파이프가 차서 멈춘다(첫 모양 확인에서 겪음). 파일로 바로 쓴다.
    with open(out / f"k6-{label}.log", "w", encoding="utf-8") as logf:
        p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env=dict(os.environ, TEST_JWT_SECRET=test_secret()))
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


def health_watch(out, stop, abort, stop_on_health=False):
    """health를 5초마다 본다. 기본은 기록만 한다(health.jsonl): 수정 요청(2026-12-31) 뒤로는 health가 늦다고 k6를 멈추지 않는다.
    처음 측정의 규칙(5초 간격 3번 잇달아 실패하면 k6를 멈춤, 지난 시험과 같음)은 부하를 일찍 끊어 힙 부족 종료를 가렸다(README 11절).
    --stop-on-health를 주면 예전처럼 멈춘다. 앱 컨테이너가 꺼지면(힙 부족 종료 등) CRASH.txt를 남기고 k6를 멈춘다(꺼진 뒤는 연결 거절뿐이다)."""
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
                    continue
            if stop_on_health and fails >= 3 and not abort.is_set():
                (out / "ABORT.txt").write_text(f"{time.time():.0f} health 3번 잇달아 실패 {json.dumps(app_state())}\n", encoding="utf-8")
                abort.set()


def cmd_one(a):
    out = Path(a.out).resolve()
    server = out / "server"
    out.mkdir(parents=True, exist_ok=True)
    set_cond(a.cond, a.cpus)
    say(f"띄우기: 조건 {a.cond}({CONDS[a.cond]['opts'] or '옵션 없음'}), 앱 CPU {a.cpus}, 결과 {out}")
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
    got = verify(a.cond, a.cpus, out)
    jar = run(["docker", "exec", APP, "sh", "-c", 'sha256sum "$APP_JAR_PATH"'], timeout=60).stdout.split()
    meta = {"cond": a.cond, "cond_opts": CONDS[a.cond], "app_cpus": a.cpus, "app_cpuset": APP_CPUSET, "other_cpuset": OTHER_CPUSET,
            "k6_cpuset": K6_CPUSET, "stages": a.stages, "verify": got, "jar_sha256_16": jar[0][:16] if jar else None,
            "jar_commit": run(["git", "-C", str(sa.t16.REPO), "rev-parse", "--short", "HEAD"]).stdout.strip(),
            "host_before": sa.t16.host(), "fake_mode": "real", "seed": 712}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    if not got["ok"]:
        say(f"!!! 옵션이 조건과 다름: {got}")
        sr.cmd_down(argparse.Namespace())
        raise SystemExit("옵션 확인 실패")
    if sa.check_egress(server):
        sr.cmd_down(argparse.Namespace())
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    say(f"확인: MaxNewSize {got['max_new_mib']}MiB, 힙 {got['max_heap_mib']}MiB, CPU {got['nano_cpus'] / 1e9} cpuset {got['cpuset']}")
    sampler = subprocess.Popen([sys.executable, str(REAL / "server_real.py"), "sampler"], stdout=open(server / "sampler.log", "a"),
                               stderr=subprocess.STDOUT, env=dict(os.environ))
    stop, abort = threading.Event(), threading.Event()
    threading.Thread(target=rss_watch, args=(out, got["pid"], stop), daemon=True).start()
    threading.Thread(target=health_watch, args=(out, stop, abort, getattr(a, 'stop_on_health', False)), daemon=True).start()
    time.sleep(20)  # 표본 몇 개를 부하 전에 남긴다(쉼 RSS)
    label = f"{a.cond}-{out.name}"
    t0, t1 = run_k6(out, label, a.stages, abort)
    time.sleep(10)
    meta.update({"k6_t0": t0, "k6_t1": t1, "app_after": app_state(), "aborted": (out / "ABORT.txt").exists(),
                 "crashed": (out / "CRASH.txt").exists(), "stop_on_health": bool(getattr(a, "stop_on_health", False)),
                 "host_after": sa.t16.host()})
    # 앱이 꺼졌으면 내리기 전에 마지막 출력에서 힙 부족 문구를 남긴다(app-warn-error.txt는 WARN·ERROR 줄만 거른다).
    tail = run(["docker", "logs", "--tail", "40", APP], timeout=60)
    oom = [x for x in ((tail.stdout or "") + (tail.stderr or "")).splitlines() if "OutOfMemoryError" in x]
    meta["oom_lines"] = oom[-3:]
    stop.set()
    sa.stop_tree(sampler)
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    sr.cmd_down(argparse.Namespace())
    egress = sa.egress_summary(server) or {}
    meta["egress_attempts"] = egress.get("egress_attempts")
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    r = run([sys.executable, str(HERE / "analyze_gc.py"), "run", "--dir", str(out)], timeout=900)
    say((r.stdout or "") + (r.stderr or "")[-2000:])
    if egress.get("egress_attempts"):
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    return out


def cmd_matrix(a):
    plan = json.loads(Path(a.plan).read_text(encoding="utf-8"))
    root = Path(a.root).resolve()
    root.mkdir(parents=True, exist_ok=True)
    log = root / "matrix.jsonl"

    def note(**kv):
        kv["t"] = round(time.time(), 1)
        with open(log, "a", encoding="utf-8") as f:
            f.write(json.dumps(kv, ensure_ascii=False) + "\n")
        say(json.dumps(kv, ensure_ascii=False))

    for item in plan["runs"]:
        name = item["name"]
        if (root / name / "result.json").exists():
            note(run=name, event="skip_done")
            continue
        note(run=name, event="start", **item)
        try:
            cmd_one(argparse.Namespace(cond=item["cond"], cpus=item.get("cpus", plan["cpus"]), out=str(root / name),
                                       stages=item.get("stages", plan.get("stages", STAGES)),
                                       stop_on_health=bool(plan.get("stop_on_health", False))))
            note(run=name, event="end", ok=(root / name / "result.json").exists())
        except SystemExit as e:
            note(run=name, event="error", reason=str(e))
            if "STOP_ALL" in str(e):
                return
        except Exception as e:  # noqa: BLE001  다음 회차를 막지 않는다
            note(run=name, event="error", reason=repr(e))
            try:
                sr.cmd_down(argparse.Namespace())
            except Exception:  # noqa: BLE001
                pass
    note(event="matrix_done")


def cmd_flags(a):
    """부하 없이 조건마다 시작할 때와 상한의 칸 크기를 JVM이 어떻게 정하는지(PrintFlagsFinal). 앱 이미지의 java로."""
    rows = []
    for cond, c in CONDS.items():
        r = run(["docker", "run", "--rm", "--cpus", "2", "-m", "956m", "trova-t89-app", "java", f"-Xmx{c['heap']}", "-Xss256k",
                 "-XX:+UseSerialGC", *c["opts"].split(), "-XX:+PrintFlagsFinal", "-version"], timeout=120)
        got = {}
        for k in ("InitialHeapSize", "MaxHeapSize", "NewSize", "MaxNewSize", "OldSize", "NewRatio", "SurvivorRatio", "MaxTenuringThreshold"):
            m = re.search(rf"\b{k}\s*=\s*(\d+)", r.stdout or "")
            got[k] = int(m.group(1)) if m else None
        rows.append({"cond": cond, "opts": c["opts"], **got})
    out = BASE / "results" / "flags.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    for x in rows:
        mib = lambda v: "-" if v is None else f"{v / 1048576:.1f}"
        print(f"{x['cond']:5} {x['opts'] or '(없음)':22} 시작 힙 {mib(x['InitialHeapSize'])} NewSize {mib(x['NewSize'])} "
              f"MaxNewSize {mib(x['MaxNewSize'])} OldSize {mib(x['OldSize'])} MaxTenuring {x['MaxTenuringThreshold']}")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    o = sub.add_parser("one")
    o.add_argument("--cond", choices=sorted(CONDS), required=True)
    o.add_argument("--cpus", default="2")
    o.add_argument("--out", required=True)
    o.add_argument("--stages", default=STAGES)
    o.add_argument("--stop-on-health", action="store_true", help="처음 측정의 중단 규칙(health 3번 실패면 k6 멈춤)")
    m = sub.add_parser("matrix")
    m.add_argument("--plan", required=True)
    m.add_argument("--root", required=True)
    sub.add_parser("flags")
    a = p.parse_args()
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    {"one": cmd_one, "matrix": cmd_matrix, "flags": cmd_flags}[a.cmd](a)


if __name__ == "__main__":
    main()

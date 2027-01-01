"""몰릴 때 앱 CPU를 쓰는 곳 찾기(#737) Windows 한 대 실행 도구. 표준 라이브러리와 JDK 도구(jcmd, JFR)만.

  python cpu_run.py one --tools on|off --kind m|solo --out <레포 밖 폴더> [--period "20 ms"] [--smoke]
  python cpu_run.py plan --out-root <레포 밖 폴더> [--from <번호>]     README 5절 차례를 처음(또는 그 번호)부터

#735의 queue_run.py(다시 시도 규칙을 넣은 k6, 그것이 부르는 #733 idle_run·#710 heap_run)를 import해서 회차 모양·옵션 확인·
히스토그램·앱 CPU 기록을 그대로 쓰고, 지난 도구는 고치지 않는다. 조건은 대기 100(지금 기본값) 하나다. 바꾸는 것은 아래뿐이다.
- 도구 켬(on): 앱 프로세스의 스레드별 CPU를 10초마다 /proc/<pid>/task/*/stat에서 읽고(threads.jsonl),
  JFR(실행 표본 jdk.ExecutionSample 하나만, --period 간격) 기록 하나를 쉼 120초 앞에서 jcmd JFR.start로 켜고 내리기 직전에 꺼서 꺼낸다.
  도구 끔(off): 둘 다 하지 않는다(지난 시험과 같이 cgroup CPU 2초 기록만).
- solo: #733 S2 회차 모양(띄우기·확인·쉼·히스토그램)에서 200명 k6 대신 API 다섯 개를 하나씩 정한 속도로 보낸다(S1).
서비스 코드, 설정 기본값, JVM 옵션은 바꾸지 않는다. JFR은 실행 중에 진단 명령으로 켜고 끈다(시작 옵션이 아님).
부하 중에는 히스토그램도 힙 덤프도 뜨지 않는다. health는 기록만 한다. 시험 서버·가짜 외부 API·시험 DB만 쓴다. 비밀값은 출력하지 않는다.
JFR 파일은 레포 밖 회차 폴더에만 둔다(레포에는 analyze_cpu.py가 모은 표본 묶음만 넣는다).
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
QUEUE_TOOLS = HERE.parents[1] / "2027-01-01-admission-queue" / "tools"
sys.path.insert(0, str(QUEUE_TOOLS))
import queue_run as qr  # noqa: E402  #735 도구(고치지 않음)

ir, hr = qr.ir, qr.hr
COND = "q100"
TOOLS = {"on": False, "period": "20 ms", "solo": False}
THREAD_EVERY_S = 10
JFC_INSIDE = "/tmp/cpu-profile.jfc"
STACK_DEPTH = 256
SOLO_SCRIPT = "/lt/2027-01-01-cpu-profile/tools/solo_api.js"
# S1: 섞은 흐름(#735 대기 100)에서 많이 보낸 API 다섯 개. 속도는 앱 CPU 0.35가 차지 않게 낮게 둔다(README 4.3).
SOLO_APIS = ["bookmarks", "trip_place_details", "trip_place_photos", "gap", "pending"]
SOLO_RATE = 10
SOLO_RATES = {"gap": 2}  # 빈 시간 추천은 칸 3개 한도라 10건/초면 64%가 503(도구 확인 회차). 성공한 요청의 CPU를 보려고 낮춘다
SOLO_SECS = 180
SOLO_REST_S = 30
SOLO_IDLE_S = 60
# README 5절 차례(재기 전에 고정). 켬·끔을 번갈아 둔다. 마지막은 S1.
PLAN = [("m", "on"), ("m", "off"), ("m", "on"), ("m", "off"), ("m", "on"), ("solo", "off")]


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [cpu_run] {msg}", flush=True)


def jfc_text(period):
    """실행 표본 하나만 켠 설정. 나머지 이벤트는 모두 끈다(목록에 없는 이벤트는 기본값이 꺼짐이지만 확인은 jfr summary로 한다)."""
    return ('<?xml version="1.0" encoding="UTF-8"?>\n<configuration version="2.0" label="cpu-profile-737">\n'
            f'  <event name="jdk.ExecutionSample"><setting name="enabled">true</setting><setting name="period">{period}</setting></event>\n'
            '</configuration>\n')


def parse_stat(line):
    """/proc stat 한 줄: tid, 이름(괄호 안, 15자에서 잘림), utime, stime(clock tick)."""
    a, b = line.index("("), line.rindex(")")
    rest = line[b + 2:].split()
    return int(line[:a].strip()), line[a + 1:b], int(rest[11]), int(rest[12])


def thread_watch(out, stop):
    """앱 프로세스 전체(/proc/<pid>/stat, 끝난 스레드 포함)와 스레드마다(task/*/stat)의 누적 CPU를 10초마다."""
    pid = hr.java_pid()
    tck = (hr.run(["docker", "exec", hr.APP, "getconf", "CLK_TCK"], timeout=20).stdout or "100").strip()
    with open(out / "threads.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps({"clk_tck": int(tck) if tck.isdigit() else 100, "pid": pid}) + "\n")
        while not stop.is_set():
            r = hr.run(["docker", "exec", hr.APP, "sh", "-c", f"cat /proc/{pid}/stat; cat /proc/{pid}/task/*/stat"], timeout=20)
            t = time.time()
            rows = []
            for line in (r.stdout or "").splitlines():
                try:
                    rows.append(parse_stat(line))
                except (ValueError, IndexError):
                    continue
            if rows:
                f.write(json.dumps({"t": round(t, 2), "p": [rows[0][2], rows[0][3]], "th": [[x[0], x[1], x[2], x[3]] for x in rows[1:]]},
                                   ensure_ascii=False) + "\n")
                f.flush()
            stop.wait(THREAD_EVERY_S)


_prev_cpu_watch = ir.cpu_watch


def cpu_watch(out, stop):
    """#733 cgroup 기록 그대로. 도구 켬이면 스레드 CPU 읽기와 JFR 기록 하나를 쉼 120초 앞에서 시작한다.
    jcmd는 컨테이너 안에서 JVM을 하나 더 띄워 CPU를 쓰므로, 켜는 것은 쉼 앞에서, 끄는 것은 모든 부하와 히스토그램이 끝난 뒤 내리기 직전에 한다."""
    if TOOLS["on"]:
        threading.Thread(target=thread_watch, args=(out, stop), daemon=True).start()
        jfr_start(out, "run")
    _prev_cpu_watch(out, stop)


ir.cpu_watch = cpu_watch


def jfr_log(out, row):
    with open(out / "jfr.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps({"t": round(time.time(), 2), **row}, ensure_ascii=False) + "\n")


def jfr_start(out, label):
    pid = hr.java_pid()
    local = out / "cpu-profile.jfc"
    local.write_text(jfc_text(TOOLS["period"]), encoding="utf-8")
    hr.run(["docker", "cp", str(local), f"{hr.APP}:{JFC_INSIDE}"], timeout=60)
    # 기본 스택 깊이 64는 Spring 필터·AOP를 지나면 컨트롤러 프레임까지 닿지 않는다. 첫 기록 전에만 바꿀 수 있는 JFR 설정이다(JVM 시작 옵션이 아님).
    c = hr.run(["docker", "exec", hr.APP, "jcmd", pid, "JFR.configure", f"stackdepth={STACK_DEPTH}"], timeout=60)
    jfr_log(out, {"event": "configure", "stackdepth": STACK_DEPTH, "rc": c.returncode, "out": (c.stdout or "").strip()[-300:]})
    r = hr.run(["docker", "exec", hr.APP, "jcmd", pid, "JFR.start", f"name=cpu-{label}", f"settings={JFC_INSIDE}",
                f"filename=/tmp/cpu-{label}.jfr"], timeout=60)
    jfr_log(out, {"event": "start", "label": label, "period": TOOLS["period"], "rc": r.returncode, "out": (r.stdout or "").strip()[-300:]})
    say(f"JFR 켬 {label}({TOOLS['period']}): rc {r.returncode}")


def jfr_stop(out, label):
    if not hr.app_state().get("running"):
        jfr_log(out, {"event": "stop", "label": label, "skipped": "앱 꺼짐"})
        return
    pid = hr.java_pid()
    r = hr.run(["docker", "exec", hr.APP, "jcmd", pid, "JFR.stop", f"name=cpu-{label}"], timeout=300)
    cp = hr.run(["docker", "cp", f"{hr.APP}:/tmp/cpu-{label}.jfr", str(out / f"cpu-{label}.jfr")], timeout=600)
    hr.run(["docker", "exec", hr.APP, "rm", "-f", f"/tmp/cpu-{label}.jfr"], timeout=60)
    size = (out / f"cpu-{label}.jfr").stat().st_size if (out / f"cpu-{label}.jfr").exists() else None
    jfr_log(out, {"event": "stop", "label": label, "rc": r.returncode, "cp_rc": cp.returncode, "bytes": size})
    say(f"JFR 끔 {label}: {size}바이트")


def run_solo(out, stop_flag):
    """S1: 아무것도 보내지 않는 60초(기준) → API마다 SOLO_RATE건/초로 SOLO_SECS초, 사이 30초 쉼. 시각을 solo.json에."""
    plan = {"rate": SOLO_RATE, "secs": SOLO_SECS, "rest_s": SOLO_REST_S, "idle": None, "apis": []}
    t_idle = time.time()
    time.sleep(SOLO_IDLE_S)
    plan["idle"] = [t_idle, time.time()]
    for api in SOLO_APIS:
        if stop_flag.is_set():
            break
        label = f"solo-{api}"
        hr.run(["docker", "rm", "-f", hr.K6_NAME])
        env = ["-e", "BASE=http://app:8080", "-e", f"API={api}", "-e", f"RATE={SOLO_RATES.get(api, SOLO_RATE)}", "-e", f"DURATION_S={SOLO_SECS}", "-e", "TEST_JWT_SECRET"]
        cmd = ["docker", "run", "--name", hr.K6_NAME, "--network", hr.NETWORK, "--cpuset-cpus", hr.K6_CPUSET, *env,
               "-v", f"{hr.sa.h.posix(hr.LT)}:/lt:ro", hr.K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json", SOLO_SCRIPT]
        t0 = time.time()
        with open(out / f"k6-{label}.log", "w", encoding="utf-8") as logf:
            p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env=dict(os.environ, TEST_JWT_SECRET=hr.sa.test_jwt_secret()))
            while p.poll() is None:
                if stop_flag.is_set() or time.time() - t0 > SOLO_SECS + 300:
                    hr.run(["docker", "kill", hr.K6_NAME])
                time.sleep(2)
        t1 = time.time()
        hr.run(["docker", "cp", f"{hr.K6_NAME}:/tmp/points-{label}.json", str(out / f"points-{label}.json")], timeout=600)
        hr.run(["docker", "rm", "-f", hr.K6_NAME])
        plan["apis"].append({"api": api, "label": label, "rate": SOLO_RATES.get(api, SOLO_RATE), "t0": t0, "t1": t1})
        (out / "solo.json").write_text(json.dumps(plan, ensure_ascii=False, indent=1), encoding="utf-8")
        say(f"S1 {api} 끝({t1 - t0:.0f}초)")
        time.sleep(SOLO_REST_S)
    return plan


_prev_k6 = hr.run_k6


def run_k6(out, label, stages, stop_flag):
    if TOOLS["solo"]:
        t0 = time.time()
        run_solo(out, stop_flag)
        return t0, time.time()
    return _prev_k6(out, label, stages, stop_flag)


hr.run_k6 = run_k6
_prev_down = hr.sr.cmd_down


def cmd_down(a):
    out = CURRENT.get("out")
    if TOOLS["on"] and out and not (out / "cpu-run.jfr").exists() and hr.app_state().get("running") is not None:
        try:
            jfr_stop(out, "run")
        except Exception as e:  # noqa: BLE001
            say(f"JFR 끄기 실패: {e!r}")
    return _prev_down(a)


hr.sr.cmd_down = cmd_down
CURRENT = {}


def cmd_one(a):
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    TOOLS.update({"on": a.tools == "on", "period": a.period, "solo": a.kind == "solo"})
    CURRENT["out"] = out
    if a.smoke:  # 도구 확인용(측정 아님): 짧은 단계. 결과는 판정에 쓰지 않는다.
        ir.M_STAGES, ir.SURGE2, ir.REST_S, hr.IDLE_WAIT_S = "50:60,150:60", "150:30", 30, 20
        globals().update(SOLO_SECS=30, SOLO_IDLE_S=20, SOLO_REST_S=10)
    say(f"{a.kind} 도구 {a.tools}(JFR {a.period if a.tools == 'on' else '없음'}), 대기 100")
    r = qr.cmd_one(argparse.Namespace(cond=COND, kind="s2" if a.kind == "solo" else "m", out=str(out), cpus=a.cpus, smoke=False))
    meta_p = out / "meta.json"
    if meta_p.exists():
        meta = json.loads(meta_p.read_text(encoding="utf-8"))
        meta.update({"cpu_profile_737": {"kind": a.kind, "tools": a.tools, "jfr_period": a.period if a.tools == "on" else None,
                                         "thread_every_s": THREAD_EVERY_S if a.tools == "on" else None, "smoke": bool(a.smoke),
                                         "jfr_stackdepth": STACK_DEPTH if a.tools == "on" else None,
                                         "solo": {"apis": SOLO_APIS, "rate": SOLO_RATE, "rates": SOLO_RATES, "secs": SOLO_SECS} if a.kind == "solo" else None}})
        meta_p.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    CURRENT.clear()
    return r


def cmd_plan(a):
    root = Path(a.out_root).resolve()
    root.mkdir(parents=True, exist_ok=True)
    for i, (kind, tools) in enumerate(PLAN, start=1):
        if i < a.from_:
            continue
        out = root / f"{i:02d}-{kind}-{tools}"
        if (out / "meta.json").exists() and json.loads((out / "meta.json").read_text(encoding="utf-8")).get("egress_attempts") is not None:
            say(f"{out.name} 이미 끝남, 건너뜀")
            continue
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "n": i, "kind": kind, "tools": tools, "period": a.period, "event": "start"}) + "\n")
        cmd_one(argparse.Namespace(tools=tools, kind=kind, out=str(out), cpus=a.cpus, period=a.period, smoke=False))
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "n": i, "kind": kind, "tools": tools, "event": "end"}) + "\n")
        time.sleep(30)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    o = sub.add_parser("one")
    o.add_argument("--tools", choices=["on", "off"], required=True)
    o.add_argument("--kind", choices=["m", "solo"], required=True)
    o.add_argument("--out", required=True)
    o.add_argument("--cpus", default="0.35")
    o.add_argument("--period", default="20 ms")
    o.add_argument("--smoke", action="store_true", help="도구 확인용 짧은 회차(측정 아님)")
    pl = sub.add_parser("plan")
    pl.add_argument("--out-root", required=True)
    pl.add_argument("--from", dest="from_", type=int, default=1)
    pl.add_argument("--cpus", default="0.35")
    pl.add_argument("--period", default="20 ms")
    a = p.parse_args()
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    {"one": cmd_one, "plan": cmd_plan}[a.cmd](a)


if __name__ == "__main__":
    main()

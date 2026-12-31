"""입장 대기 줄 비교(#735) Windows 한 대 실행 도구. 표준 라이브러리만.

  python queue_run.py one --cond q100|q50|q30 --kind m|s2 --out <레포 밖 폴더>
  python queue_run.py plan --out-root <레포 밖 폴더> [--from <번호>]     README 5절 차례를 처음(또는 그 번호)부터 이어서

#733의 idle_run.py(그리고 그것이 부르는 #710 heap_run.py)를 import해서 회차 모양을 그대로 쓰고 고치지 않는다. 바꾸는 것은 네 가지다.
- 조건: APP_ADMISSION_MAX_QUEUE 하나(compose.queue.yml). 처리기 캐시·문장 캐시는 지금 값(200·256) 그대로.
- k6: mix_app_retry.js(앱 다시 시도 규칙 사본). 나머지(이미지, 묶을 CPU, 씨앗, 단계)는 heap_run.run_k6와 같다.
- 조건 확인: 앱 컨테이너 안 APP_ADMISSION_MAX_QUEUE가 조건 값과 다르면 띄운 것을 내리고 멈춘다.
- 내리기 직전 시험 Prometheus(운영과 같은 15초 긁기)에서 입장 지표(대기 수·처리 중·거절 사유별 누계)를 prom.json으로 받아 둔다.
부하 중에는 히스토그램도 힙 덤프도 뜨지 않는다. health는 기록만 하고, 앱 컨테이너가 꺼졌을 때만 k6를 멈추고 꺼짐으로 센다.
시험 서버·가짜 외부 API·시험 DB만 쓴다. 비밀값은 출력하지 않는다.
"""
import argparse
import json
import os
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
IDLE_TOOLS = HERE.parents[1] / "2026-12-31-idle-heap" / "tools"
sys.path.insert(0, str(IDLE_TOOLS))
import idle_run as ir  # noqa: E402  #733 도구(고치지 않음)

hr = ir.hr
OVERRIDE = HERE / "compose.queue.yml"
QUEUES = {"q100": 100, "q50": 50, "q30": 30}
# 처리기 캐시·문장 캐시는 조건과 상관없이 지금 값. idle_run이 CONDS[cond]로 환경 변수를 넣으므로 같은 값을 준다.
ir.CONDS = {c: (200, 256) for c in QUEUES}
K6_SCRIPT = "/lt/2027-01-01-admission-queue/tools/mix_app_retry.js"
PROM = "http://127.0.0.1:19390"
# README 5절 차례(재기 전에 고정). 자리 합이 조건마다 같다(M 1~12: 26, S2 13~24: 74).
PLAN = [("m", "q100"), ("m", "q50"), ("m", "q30"), ("m", "q30"), ("m", "q50"), ("m", "q100"),
        ("m", "q50"), ("m", "q100"), ("m", "q30"), ("m", "q30"), ("m", "q100"), ("m", "q50"),
        ("s2", "q100"), ("s2", "q50"), ("s2", "q30"), ("s2", "q30"), ("s2", "q50"), ("s2", "q100"),
        ("s2", "q50"), ("s2", "q100"), ("s2", "q30"), ("s2", "q30"), ("s2", "q100"), ("s2", "q50")]
CURRENT = {}

_prev_compose = ir.compose_cmd


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


hr.compose_cmd = compose_cmd
hr.sa.compose_cmd = compose_cmd
hr.sa.h.compose_cmd = compose_cmd
hr.sa.t16.compose_cmd = compose_cmd
ir.compose_cmd = compose_cmd


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [queue_run] {msg}", flush=True)


def app_env(out):
    """앱 컨테이너가 받은 세 환경 변수. 대기 줄이 조건과 다르면 idle_run의 조건 확인이 실패하게 처리기 값을 비워 돌려준다(그러면 내리고 멈춘다)."""
    got = {}
    for k in ("SERVER_TOMCAT_PROCESSOR_CACHE", "APP_PG_STATEMENT_CACHE_QUERIES", "APP_ADMISSION_MAX_QUEUE"):
        got[k] = (hr.run(["docker", "exec", hr.APP, "printenv", k], timeout=30).stdout or "").strip()
    (out / "app-env.json").write_text(json.dumps(got), encoding="utf-8")
    want = str(QUEUES[CURRENT["cond"]])
    if got["APP_ADMISSION_MAX_QUEUE"] != want:
        say(f"!!! 대기 줄 환경 변수 {got['APP_ADMISSION_MAX_QUEUE']!r}, 정한 값 {want}")
        return {**got, "SERVER_TOMCAT_PROCESSOR_CACHE": ""}
    return got


ir.app_env = app_env


def run_k6(out, label, stages, stop_flag):
    """heap_run.run_k6와 같고 스크립트만 mix_app_retry.js다."""
    hr.run(["docker", "rm", "-f", hr.K6_NAME])
    env = ["-e", "BASE=http://app:8080", "-e", f"LABEL={label}", "-e", f"RUN_ID={int(time.time())}", "-e", "SEED=712", "-e", "MODE=mix",
           "-e", f"STAGES={stages}", "-e", "TEST_JWT_SECRET"]
    cmd = ["docker", "run", "--name", hr.K6_NAME, "--network", hr.NETWORK, "--cpuset-cpus", hr.K6_CPUSET, *env,
           "-v", f"{hr.sa.h.posix(hr.LT)}:/lt:ro", hr.K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json", K6_SCRIPT]
    total = sum(10 + int(s.split(":")[1]) for s in stages.split(","))
    t0 = time.time()
    with open(out / f"k6-{label}.log", "w", encoding="utf-8") as logf:
        p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env=dict(os.environ, TEST_JWT_SECRET=hr.sa.test_jwt_secret()))
        while p.poll() is None:
            if stop_flag.is_set():
                hr.run(["docker", "kill", hr.K6_NAME])
            time.sleep(2)
            if time.time() - t0 > total + 300:
                hr.run(["docker", "kill", hr.K6_NAME])
    t1 = time.time()
    hr.run(["docker", "cp", f"{hr.K6_NAME}:/tmp/points-{label}.json", str(out / f"points-{label}.json")], timeout=600)
    hr.run(["docker", "rm", "-f", hr.K6_NAME])
    return t0, t1


hr.run_k6 = run_k6


def prom_dump(out, t0, t1):
    """입장 지표를 시험 Prometheus에서 15초 간격 그대로 받는다. 대기 수는 15초마다 찍은 값이라 그 사이 최댓값은 놓칠 수 있다(README 3절)."""
    res = {"t0": t0, "t1": t1, "step": 15, "series": {}}
    for name, q in {"waiting": "trova_admission_waiting", "active": "trova_admission_active",
                    "rejected": "trova_admission_rejected_total", "max_queue_probe": "trova_admission_max"}.items():
        url = f"{PROM}/api/v1/query_range?" + urllib.parse.urlencode({"query": q, "start": f"{t0:.0f}", "end": f"{t1:.0f}", "step": "15"})
        try:
            with urllib.request.urlopen(url, timeout=30) as r:
                res["series"][name] = json.loads(r.read().decode())["data"]["result"]
        except Exception as e:  # noqa: BLE001
            res["series"][name] = f"실패 {e!r}"
    (out / "prom.json").write_text(json.dumps(res), encoding="utf-8")
    say(f"Prometheus 입장 지표 받음: {[k for k, v in res['series'].items() if isinstance(v, list) and v]}")


_prev_down = hr.sr.cmd_down


def cmd_down(a):
    out = CURRENT.get("out")
    if out and not (out / "prom.json").exists() and hr.app_state().get("running") is not None:
        try:
            prom_dump(out, CURRENT["t0"], time.time())
        except Exception as e:  # noqa: BLE001
            say(f"Prometheus 받기 실패: {e!r}")
    return _prev_down(a)


hr.sr.cmd_down = cmd_down


def cmd_one(a):
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    CURRENT.update({"cond": a.cond, "out": out, "t0": time.time()})
    os.environ["QUEUE_MAX_QUEUE"] = str(QUEUES[a.cond])
    if getattr(a, "smoke", False):  # 도구 확인용(측정 아님): 짧은 단계. 결과는 판정에 쓰지 않는다.
        ir.M_STAGES, ir.SURGE2, ir.S2_STAGES, ir.REST_S, hr.IDLE_WAIT_S = "60:40", "60:30", "60:30", 30, 20
    say(f"{a.kind} {a.cond}: APP_ADMISSION_MAX_QUEUE={QUEUES[a.cond]}")
    r = ir.cmd_one(argparse.Namespace(cond=a.cond, kind=a.kind, out=str(out), cpus=a.cpus))
    meta_p = out / "meta.json"
    if meta_p.exists():
        meta = json.loads(meta_p.read_text(encoding="utf-8"))
        meta.update({"smoke": bool(getattr(a, "smoke", False)), "max_queue": QUEUES[a.cond], "k6_script": "2027-01-01-admission-queue/tools/mix_app_retry.js",
                     "queue_env_ok": (meta.get("app_env") or {}).get("APP_ADMISSION_MAX_QUEUE") == str(QUEUES[a.cond])})
        meta_p.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    CURRENT.clear()
    return r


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
    o.add_argument("--cond", choices=list(QUEUES), required=True)
    o.add_argument("--kind", choices=["m", "s2"], required=True)
    o.add_argument("--out", required=True)
    o.add_argument("--cpus", default="0.35")
    o.add_argument("--smoke", action="store_true", help="도구 확인용 짧은 회차(측정 아님)")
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

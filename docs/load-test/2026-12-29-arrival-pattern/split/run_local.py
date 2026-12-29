"""몰림 때 1초 늦은 도착 원인 확인(#702). 윈도우 한 대에서 k6 컨테이너를 앱과 같은 도커 내부망에 붙여 잰다(와이파이 없음).
표준 라이브러리만. 서버는 server.py build·up으로 미리 띄우고, 이 도구는 앱만 연결 대기열 크기를 바꿔 다시 만든 뒤 몰림을 보낸다.

  python run_local.py block --out <결과 폴더> --block a1 --accept-count 100 --cases S1,S2,S2,S2,...
      1) 앱을 ACCEPT_COUNT로 다시 만든다(compose.accept-count.yml, 접근 기록·GC 기록은 <결과 폴더>/server/evidence-<block>).
      2) 예열: 고른 도착 초당 80건 20초(결과로 쓰지 않음).
      3) 경우마다: 앱·k6 쪽 네트워크 카운터(/proc/net/netstat, /proc/net/snmp)를 읽고 → k6(grafana/k6:2.2.0, 같은 내부망) →
         analyze.py case → 3초 뒤 카운터를 다시 읽어 차이를 net.jsonl에 한 줄 남긴다. 경우 사이 --cooldown초.
      재는 동안 윈도우 프로세스 CPU를 10초마다 win-procs.log에 남긴다(겹친 회차를 가리려고).
  python run_local.py client-down       k6 쪽 네트워크를 잡고 있는 컨테이너(trova-702-client)를 지운다.

경우 이름: S1 = 496건을 1초에 고르게, S2 = 496건을 100ms에, S3 = S2를 VU 10개로(발생기가 밀리게 일부러),
          stress = 스트레스 짧게(초당 80 → 120, 각 10초), stress-vus2 = 같은 것을 VU 2개로(발생기가 밀리게 일부러).
운영 서버·운영 DB·실제 외부 API는 쓰지 않는다(server.py up의 가짜 외부 API). 비밀값은 출력하지 않는다(토큰은 시험 앱 전용, 레포 밖).
"""
import argparse
import json
import os
import subprocess
import sys
import threading
import time
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import server as srv  # noqa: E402  compose 명령(T89 + 접근 기록)과 호스트 확인을 그대로 쓴다
from analyze import MEASURE_NAMES  # noqa: E402  겹침 판정과 같은 목록

h = srv.h
ACCEPT_OVERRIDE = HERE / "compose.accept-count.yml"
K6_IMAGE = "grafana/k6:2.2.0"
CLIENT = "trova-702-client"
APP_CONTAINER = "trova-t89-app-1"
NETWORK = "trova-t89_backend"
USERS = 750
N = 496
CASES = {
    "S1": {"mode": "shape", "n": N, "window_ms": 1000, "vus": 0},
    "S2": {"mode": "shape", "n": N, "window_ms": 100, "vus": 0},
    "S3": {"mode": "shape", "n": N, "window_ms": 100, "vus": 10},
    "stress": {"mode": "stress", "rates": "80,120", "hold_s": 10, "vus": 0},
    "stress-vus2": {"mode": "stress", "rates": "80,120", "hold_s": 10, "vus": 2},
}
KNOWN = MEASURE_NAMES | {"java", "python", "node", "gradle", "qemu-system-x86_64", "emulator", "adb", "k6", "pwsh", "bash", "git", "claude",
                         "code", "chrome", "msedge", "msmpeng", "searchindexer", "tiworker", "trustedinstaller", "svchost", "explorer",
                         "dwm", "csrss", "orca", "electron", "slack", "kakaotalk", "onedrive", "windowsupdate", "mousocoreworker"}


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [local] {msg}", flush=True)


def run(cmd, check=True, timeout=600, capture=True, env=None):
    r = subprocess.run(cmd, capture_output=capture, text=True, encoding="utf-8", errors="replace", timeout=timeout, env=env)
    if check and r.returncode != 0:
        raise SystemExit(f"명령 실패({r.returncode}): {' '.join(cmd[:4])} ... {(r.stderr or '')[-400:]}")
    return r


# ---------- 네트워크 카운터 ----------

def parse_netstat(text):
    """/proc/net/netstat·/proc/net/snmp 내용: '이름: 키...' 줄과 '이름: 값...' 줄이 번갈아 온다. {'TcpExt.ListenOverflows': n, ...}"""
    out, header = {}, {}
    for line in text.splitlines():
        if ":" not in line:
            continue
        name, rest = line.split(":", 1)
        parts = rest.split()
        if not parts:
            continue
        if name not in header or header[name] is None:
            header[name] = parts
            continue
        keys, header[name] = header[name], None
        for k, v in zip(keys, parts):
            try:
                out[f"{name}.{k}"] = int(v)
            except ValueError:
                pass
    return out


def counters(container):
    r = run(["docker", "exec", container, "cat", "/proc/net/netstat", "/proc/net/snmp"], check=False, timeout=30)
    return parse_netstat(r.stdout) if r.returncode == 0 else {}


def diff_counters(before, after):
    return {k: after[k] - before.get(k, 0) for k in sorted(after) if after[k] - before.get(k, 0) != 0}


# ---------- 윈도우 프로세스 기록 ----------

PS_PROCS = "Get-Process | ForEach-Object { '{0},{1},{2}' -f $_.ProcessName, $_.Id, [math]::Round([double]$_.CPU, 1) }"


def proc_snapshot():
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-Command", PS_PROCS], capture_output=True, text=True, timeout=60,
                           encoding="utf-8", errors="replace")
    except (OSError, subprocess.TimeoutExpired):
        return {}
    snap = {}
    for line in r.stdout.splitlines():
        parts = line.rsplit(",", 2)
        if len(parts) != 3:
            continue
        try:
            snap[(parts[0], int(parts[1]))] = float(parts[2] or 0)
        except ValueError:
            continue
    return snap


def proc_watch(path, stop, own_pids):
    """10초마다 CPU를 0.5초 넘게 더 쓴 프로세스를 'HH:MM:SS 이름:PID:늘어난 CPU초' 줄로 남긴다. 알려진 이름 밖은 '기타'로 가린다.
    자기 기록 도구와 이 측정의 파이썬은 own_pids로 표시(이름 뒤 '*')."""
    prev, prev_t = proc_snapshot(), time.time()
    with open(path, "a", encoding="utf-8") as f:
        while not stop.wait(10):
            cur, t = proc_snapshot(), time.time()
            items = []
            for key, cpu in cur.items():
                d = cpu - prev[key] if key in prev else cpu  # 새로 뜬 프로세스는 그동안 쓴 CPU 전부
                if d >= 0.5:
                    name = key[0] if key[0].lower() in KNOWN else "기타"
                    items.append((d, f"{name}{'*' if key[1] in own_pids else ''}:{key[1]}:{d:.1f}"))
            items.sort(reverse=True)
            f.write(f"{datetime.now():%H:%M:%S} {round(t - prev_t, 1)}s " + " ".join(x for _, x in items) + "\n")
            f.flush()
            prev, prev_t = cur, t


# ---------- 앱 다시 만들기 ----------

def app_env(evidence):
    st = json.loads((h.STATE_DIR / "current.json").read_text(encoding="utf-8"))
    out = Path(st["out"])
    return dict(os.environ, CERT_DIR=h.posix(Path(st["private"]) / "certs"), GATE_STATE_DIR=h.posix(out / "gate"),
                EVIDENCE_DIR=h.posix(evidence), SECRETS_FILE=h.posix(srv.T89 / "secrets.fake.env"), BIND_IP="127.0.0.1",
                GOOGLE_CAP="0"), out


def recreate_app(accept_count, evidence, app_cpuset=""):
    env, _ = app_env(evidence)
    env["ACCEPT_COUNT"] = str(accept_count)
    if app_cpuset:
        env["APP_CPUSET"] = app_cpuset
    evidence.mkdir(parents=True, exist_ok=True)
    cmd = srv.compose_cmd("a", "fake")
    i = cmd.index("-p")
    cmd = cmd[:i] + ["-f", str(ACCEPT_OVERRIDE)] + cmd[i:]
    say(f"앱 다시 만들기: accept-count {accept_count}, 기록 {evidence.name}")
    run(cmd + ["up", "-d", "--no-deps", "--force-recreate", "app"], env=env, timeout=300)
    for _ in range(150):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{h.APP_PORT}/actuator/health", timeout=3) as r:
                if r.status == 200 and b"UP" in r.read():
                    break
        except Exception:
            pass
        time.sleep(2)
    else:
        raise SystemExit("앱이 300초 안에 UP이 되지 않음")
    got = run(["docker", "exec", APP_CONTAINER, "printenv", "SERVER_TOMCAT_ACCEPT_COUNT"], check=False).stdout.strip()
    somax = run(["docker", "exec", APP_CONTAINER, "cat", "/proc/sys/net/core/somaxconn"], check=False).stdout.strip()
    # 실제로 열린 backlog. 앱 이미지에 ss가 없어 예전에는 늘 빈 값이었다(#702 검증 지적). ss의 Send-Q와 같은 값(sock_diag의
    # idiag_wqueue)을 listen_backlog.py로 읽는다(#703). 키 이름은 예전 blocks.jsonl과 같게 둔다.
    with open(HERE / "listen_backlog.py", "rb") as f:
        ss = subprocess.run(["docker", "exec", "-i", APP_CONTAINER, "python3", "-", "8080"], input=f.read(),
                            capture_output=True, timeout=60).stdout.decode("utf-8", "replace").strip()
    return {"accept_count_env": got, "somaxconn": somax, "ss_listen": ss or "확인 못함"}


def ensure_client():
    r = run(["docker", "ps", "-q", "--filter", f"name=^{CLIENT}$"], check=False)
    if r.stdout.strip():
        return
    run(["docker", "rm", "-f", CLIENT], check=False)
    run(["docker", "run", "-d", "--name", CLIENT, "--network", NETWORK, "--entrypoint", "sleep", K6_IMAGE, "infinity"])
    say(f"k6 쪽 네트워크 컨테이너 {CLIENT}를 {NETWORK}에 붙임")


def client_down(_a=None):
    run(["docker", "rm", "-f", CLIENT], check=False)
    say(f"{CLIENT} 지움")


# ---------- 경우 하나 ----------

K6_DOCKER_ENV = []  # block --k6-env·--k6-cpuset으로 채운다. k6 프로세스 설정이고 판정 기준과는 상관없다
K6_SCRIPT_ENV = []  # block --warm으로 채운다(몰림 전 데우기, 앱이 아닌 toxiproxy API로)
WARM_URL = "http://toxiproxy:8474/version"


def k6_case(out, tokens_dir, label, spec, pre_s):
    env = ["-e", "BASE=http://app:8080", "-e", "TOKENS=/tokens/tokens.json", "-e", f"USERS={USERS}", "-e", f"LABEL={label}",
           "-e", f"VUS={spec.get('vus', 0)}"]
    if spec["mode"] == "shape":
        env += ["-e", "MODE=shape", "-e", f"N={spec['n']}", "-e", f"WINDOW_MS={spec['window_ms']}", "-e", f"PRE_S={pre_s}",
                "-e", "PROBE_S=0", "-e", "RETRY=none", "-e", "BASE_RATE=0", *K6_SCRIPT_ENV]
        an = ["--mode", "shape", "--n", str(spec["n"]), "--window-ms", str(spec["window_ms"]), "--name", label,
              "--scenario", spec["scenario"], "--retry", "none", "--plan-rate", "160"]
    elif spec["mode"] == "rate":
        env += ["-e", "MODE=rate", "-e", f"RATE={spec['rate']}", "-e", f"DURATION_S={spec['duration_s']}"]
        an = ["--mode", "rate", "--n", str(spec["rate"] * spec["duration_s"]), "--duration-s", str(spec["duration_s"]),
              "--rate", str(spec["rate"])]
    else:
        env += ["-e", "MODE=stress", "-e", f"STRESS_RATES={spec['rates']}", "-e", f"HOLD_S={spec['hold_s']}"]
        an = ["--mode", "stress", "--n", "0", "--stress-rates", spec["rates"], "--hold-s", str(spec["hold_s"]), "--baseline-p95", "0"]
    # k6 결과(초당 수천 줄 JSON)를 윈도우 폴더 바인드 마운트에 바로 쓰면 Docker Desktop 파일 공유를 거치며 dllhost.exe가 한 코어의
    # 50~62%를 썼다(#702 검증 재현). 그래서 컨테이너 안(/tmp)에 쓰고, 회차가 끝난 뒤 docker cp로 한 번에 꺼낸다(#703).
    name = "trova-702-k6"
    run(["docker", "rm", "-f", name], check=False)
    cmd = ["docker", "run", "--name", name, "--network", f"container:{CLIENT}", *K6_DOCKER_ENV,
           "-v", f"{HERE}:/scripts:ro", "-v", f"{tokens_dir}:/tokens:ro",
           K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json", *env, "/scripts/arrival_mac.js"]
    t0 = time.time()
    r = run(cmd, check=False, timeout=900)
    t1 = time.time()
    run(["docker", "cp", f"{name}:/tmp/points-{label}.json", str(out / f"points-{label}.json")], check=False)
    run(["docker", "rm", "-f", name], check=False)
    (out / f"k6-{label}.log").write_text((r.stdout or "") + (r.stderr or ""), encoding="utf-8")
    a = run([sys.executable, str(HERE / "analyze.py"), "case", "--points", str(out / f"points-{label}.json"), "--label", label,
             "--out-dir", str(out), *an], check=False, env=dict(os.environ, PYTHONIOENCODING="utf-8"))
    say((a.stdout or a.stderr or "").strip())
    return t0, t1


def cmd_block(a):
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    hs = srv.host()
    say(f"호스트: 남은 메모리 {hs['avail_mb']}MB, 에뮬레이터 {hs['emulators']}개")
    if hs["emulators"] != 0 or (hs["avail_mb"] or 0) < srv.CASE_MIN_AVAIL_MB:
        raise SystemExit("호스트 조건이 맞지 않아 재지 않음")
    tokens_dir = h.STATE_DIR / "t702-tokens"
    tokens_dir.mkdir(parents=True, exist_ok=True)
    if not (tokens_dir / "tokens.json").exists() or time.time() - (tokens_dir / "tokens.json").stat().st_mtime > 6 * 3600:
        run([sys.executable, str(srv.T89 / "make_tokens.py"), "--users", str(USERS), "--out", str(tokens_dir / "tokens.json")])
    for kv in a.k6_env or []:
        K6_DOCKER_ENV.extend(["-e", kv])
    if a.k6_cpuset:
        K6_DOCKER_ENV.extend(["--cpuset-cpus", a.k6_cpuset])
    if a.warm:
        K6_SCRIPT_ENV.extend(["-e", f"WARM_URL={WARM_URL}", "-e", "WARM_RATE=300"])
    stop = threading.Event()
    own = {os.getpid()}
    threading.Thread(target=proc_watch, args=(out / "win-procs.log", stop, own), daemon=True).start()
    try:
        evidence = out / "server" / f"evidence-{a.block}"
        info = recreate_app(a.accept_count, evidence, a.app_cpuset)
        info["app_cpuset"] = run(["docker", "inspect", "-f", "{{.HostConfig.CpusetCpus}} {{.HostConfig.NanoCpus}}", APP_CONTAINER],
                                 check=False).stdout.strip()
        info.update({"block": a.block, "accept_count": a.accept_count, "at": datetime.now().isoformat(timespec="seconds"),
                     "evidence": evidence.name, "host": hs, "run_local_pid": os.getpid(), "k6_env": a.k6_env or [], "k6_cpuset": a.k6_cpuset, "warm": a.warm})
        with open(out / "blocks.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps(info, ensure_ascii=False) + "\n")
        say(f"앱 설정: accept-count 환경 변수 {info['accept_count_env'] or '(없음)'}, somaxconn {info['somaxconn']}, "
            f"듣는 소켓 {info['ss_listen'].splitlines()[-1:] or '(ss 없음)'}")
        ensure_client()
        if not a.no_warm:
            k6_case(out, tokens_dir, f"{a.block}-warm", {"mode": "rate", "rate": 80, "duration_s": 20}, a.pre_s)
            time.sleep(a.cooldown)
        for k, name in enumerate(a.cases.split(","), start=a.start_index):
            spec = dict(CASES[name], scenario=name)
            label = f"{a.block}-{k:02d}-{name.lower()}"
            say(f"{label}: {spec}")
            c_app0, c_cli0 = counters(APP_CONTAINER), counters(CLIENT)
            t0, t1 = k6_case(out, tokens_dir, label, spec, a.pre_s)
            time.sleep(3)
            c_app1, c_cli1 = counters(APP_CONTAINER), counters(CLIENT)
            row = {"label": label, "block": a.block, "accept_count": a.accept_count, "scenario": name, "evidence": evidence.name,
                   "k6_start": round(t0, 1), "k6_end": round(t1, 1), "app": diff_counters(c_app0, c_app1),
                   "client": diff_counters(c_cli0, c_cli1)}
            with open(out / "net.jsonl", "a", encoding="utf-8") as f:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
            ap = row["app"]
            say(f"  앱 ListenOverflows {ap.get('TcpExt.ListenOverflows', 0)}, ListenDrops {ap.get('TcpExt.ListenDrops', 0)}, "
                f"SYN-ACK 등 재전송(TCPSynRetrans) {ap.get('TcpExt.TCPSynRetrans', 0)}, k6 쪽 TCPSynRetrans "
                f"{row['client'].get('TcpExt.TCPSynRetrans', 0)}")
            time.sleep(a.cooldown)
    finally:
        stop.set()


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("block")
    b.add_argument("--out", required=True)
    b.add_argument("--block", required=True)
    b.add_argument("--accept-count", type=int, required=True)
    b.add_argument("--cases", required=True)
    b.add_argument("--start-index", type=int, default=1)
    b.add_argument("--cooldown", type=int, default=20)
    b.add_argument("--pre-s", type=int, default=3)
    b.add_argument("--no-warm", action="store_true")
    b.add_argument("--k6-env", action="append", help="k6 컨테이너 환경 변수(예: GOGC=off). blocks.jsonl에 남는다")
    b.add_argument("--k6-cpuset", default="", help="k6 컨테이너를 묶을 가상 머신 CPU(예: 8-15)")
    b.add_argument("--app-cpuset", default="2-3", help="앱 컨테이너를 묶을 가상 머신 CPU(compose.accept-count.yml, 두 구성에 같게)")
    b.add_argument("--warm", action="store_true", help="몰림 전 k6 데우기(toxiproxy API로 초당 300건)")
    sub.add_parser("client-down")
    a = p.parse_args()
    {"block": cmd_block, "client-down": client_down}[a.cmd](a)


if __name__ == "__main__":
    main()

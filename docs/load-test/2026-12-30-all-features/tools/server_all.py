"""모든 기능 부하 시험(#700) Windows 서버 도구(표준 라이브러리만). T16 split/server.py와 T89 harness.py를 import해서 쓰고 고치지 않는다.

  python server_all.py build [--ref ae9a79c8]   그 커밋 소스로 JAR + 앱 이미지(T16 build 그대로)
  python server_all.py up --limits relaxed      구성 A·가짜 외부 API·DB 31ms·seed prod10x + 이 시험의 덧붙임(아래) 띄우기
  python server_all.py up --limits prod         서버 전체 AI·Google 한도를 운영값 그대로 둔 회차(짧은 비교용)
  python server_all.py sampler                  T89 sampler + 호스트·프로그램 기록 + 연결 대기열 넘침 카운터 + 바깥 연결 감시(다른 창)
  python server_all.py db-check --tag <이름>    행 수·순서 값 확인(verify_db.py). 기능마다 쓰기 시험 앞뒤에
  python server_all.py down                     호출 수·바깥 연결 수를 남기고 내림
  python server_all.py smoke                    윈도우 안에서 아주 낮은 부하로 모든 시험 함수를 한 번씩(k6 도커, 18080)

덧붙임(compose.all-features.yml): fake_more.py 가짜 외부 API, NAT 없는 망, egress-watch, 관리자 5명, 시험 전용 VAPID 키, 한도 값.
시험 전용 비밀값(VAPID 비공개 키)은 레포 밖 상태 폴더(T89 STATE_DIR/t700)에만 둔다. 출력하지 않는다.
운영 서버·운영 DB·실제 외부 API는 쓰지 않는다.
"""
import argparse
import base64
import json
import os
import re
import subprocess
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
SPLIT = BASE.parent / "2026-12-29-arrival-pattern" / "split"
sys.path.insert(0, str(SPLIT))
import server as t16  # noqa: E402  T16 도구(고치지 않음). import하면 T89 harness도 따라온다.

h = t16.h
OVERRIDE = HERE / "compose.all-features.yml"
PRIVATE = h.STATE_DIR / "t700"
STATE = PRIVATE / "state.json"
ADMIN_IDS = list(range(741, 746))  # 지어낸 관리자(seed 사용자 741~745)
LIMITS = {
    # 서버 전체 한도. relaxed: 가짜 외부 API라 실제 경로를 재려고 크게 푼다. prod: application.yml 기본값(운영과 같음).
    "relaxed": {"T700_GEMINI_DAILY_LIMIT": "10000000", "T700_GEMINI_EMBEDDING_DAILY_LIMIT": "10000000",
                "T700_GOOGLE_PLACES_MONTHLY_CAP": "10000000", "T700_PHOTOS_GOOGLE_MONTHLY_CAP": "10000000"},
    "prod": {"T700_GEMINI_DAILY_LIMIT": "450", "T700_GEMINI_EMBEDDING_DAILY_LIMIT": "900",
             "T700_GOOGLE_PLACES_MONTHLY_CAP": "450", "T700_PHOTOS_GOOGLE_MONTHLY_CAP": "500"},
}
SAN_HOSTS = ["generativelanguage.googleapis.com", "places.googleapis.com", "maps.googleapis.com", "dapi.kakao.com",
             "img.fakecdn.test", "blog.fakeblog.test", "exp.host", "fcm.googleapis.com", "updates.push.services.mozilla.com",
             "web.push.apple.com", "api.push.apple.com", "api.openweathermap.org", "kauth.kakao.com", "kapi.kakao.com",
             "eu.posthog.com", "us.posthog.com", "www.youtube.com",
             "www.instagram.com", "oauth2.googleapis.com", "www.googleapis.com"]


def ingest_host():
    """앱 오류 알림 수집 주소(코드 기본값)를 서비스 코드에서 읽는다. 이 도구에 주소를 따로 적지 않으려고."""
    src = (HERE.parents[3] / "src/main/java/com/trova/backend/shipandping/ShipAndPingConfig.java").read_text(encoding="utf-8")
    m = re.search(r'URI\.create\("https://([^/"]+)/', src)
    return m.group(1) if m else "ingest.invalid"


os.environ.setdefault("T700_INGEST_HOST", ingest_host())
SAN_HOSTS.append(os.environ["T700_INGEST_HOST"])
_t16_compose = t16.compose_cmd


def compose_cmd(config, external):
    cmd = _t16_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


def make_certs(cert_dir):
    if (cert_dir / "ext.pem").exists():
        return
    cert_dir.mkdir(parents=True, exist_ok=True)
    san = "subjectAltName=" + ",".join("DNS:" + x for x in SAN_HOSTS)
    for cmd in (["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "7", "-keyout", "/certs/ext.key",
                 "-out", "/certs/ext.pem", "-subj", "/CN=t700-external", "-addext", san,
                 "-addext", "basicConstraints=critical,CA:FALSE", "-addext", "extendedKeyUsage=serverAuth"],
                ["chmod", "644", "/certs/ext.key", "/certs/ext.pem"]):
        h.run(["docker", "run", "--rm", "-v", f"{h.posix(cert_dir)}:/certs", "trova-t89-app", *cmd], capture=True)


h.compose_cmd = compose_cmd
t16.compose_cmd = compose_cmd
h.make_certs = make_certs


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [server_all] {msg}", flush=True)


def load():
    return json.loads(STATE.read_text(encoding="utf-8")) if STATE.exists() else {}


def save(d):
    PRIVATE.mkdir(parents=True, exist_ok=True)
    STATE.write_text(json.dumps(d, ensure_ascii=False, indent=1), encoding="utf-8")


def private_env():
    """시험 전용 VAPID 키(P-256)를 한 번 만들어 레포 밖에 둔다. 값은 출력하지 않는다."""
    path = PRIVATE / "private.env"
    if path.exists():
        return path
    PRIVATE.mkdir(parents=True, exist_ok=True)
    script = ("openssl ecparam -name prime256v1 -genkey -noout -out /tmp/k.pem && "
              "openssl pkcs8 -topk8 -nocrypt -in /tmp/k.pem -outform DER | base64 -w0 && echo && "
              "openssl ec -in /tmp/k.pem -pubout -outform DER 2>/dev/null | base64 -w0")
    r = subprocess.run(["docker", "run", "--rm", "trova-t89-app", "sh", "-c", script], capture_output=True, text=True, check=True)
    priv_b64, spki_b64 = [x.strip() for x in r.stdout.strip().splitlines()]
    point = base64.b64decode(spki_b64)[-65:]
    pub = base64.urlsafe_b64encode(point).rstrip(b"=").decode()
    path.write_text(f"# 시험 서버 전용 VAPID 키(#700). 커밋하지 않는다.\nVAPID_PUBLIC_KEY={pub}\nVAPID_PRIVATE_KEY={priv_b64}\n"
                    "VAPID_SUBJECT=mailto:loadtest@example.invalid\n", encoding="utf-8")
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    say("시험 전용 VAPID 키를 만들었다(레포 밖, 값은 출력하지 않음)")
    return path


def jwt_secret():
    """시험 서버 전용 JWT 비밀값. 레포 밖 jwt.env 한 줄(T700_JWT_SECRET=...). 맥에도 같은 파일을 둔다(사람이 옮김). 출력하지 않는다."""
    path = PRIVATE / "jwt.env"
    if not path.exists():
        import secrets
        PRIVATE.mkdir(parents=True, exist_ok=True)
        path.write_text("T700_JWT_SECRET=" + secrets.token_urlsafe(48) + "\n", encoding="utf-8")
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
        say(f"시험 전용 JWT 비밀값을 만들었다(레포 밖 {path.name}, 값은 출력하지 않음)")
    return path.read_text(encoding="utf-8").strip().split("=", 1)[1]


def dc(*args, check=True, capture=True, timeout=120, input=None):
    """compose 명령. 값이 정해지지 않은 변수는 문법만 맞추는 자리값으로 채우고, 이미 정한 환경 변수가 이긴다."""
    env = {"CERT_DIR": ".", "GATE_STATE_DIR": ".", "EVIDENCE_DIR": load().get("evidence", "."),
           "SECRETS_FILE": str(t16.T89 / "secrets.fake.env"), "T700_PRIVATE_ENV": str(PRIVATE / "private.env"),
           "T700_ADMIN_USERS": "x", "T700_JWT_SECRET": "x", **LIMITS["prod"]}
    env.update(os.environ)
    return subprocess.run(compose_cmd("a", "fake") + list(args), env=env, capture_output=capture, text=True, input=input,
                          encoding="utf-8", errors="replace", check=check, timeout=timeout)


def cmd_up(a):
    if a.smoke:  # 도구 확인용(측정 아님): 띄우기 전 남은 메모리 조건만 4GB로 낮춘다. 이 결과는 측정에 쓰지 않는다.
        t16.MIN_AVAIL_MB = 4000
    env_file = private_env()
    os.environ["T700_JWT_SECRET"] = jwt_secret()
    os.environ.update(LIMITS[a.limits])
    os.environ["T700_PRIVATE_ENV"] = h.posix(env_file)
    os.environ["T700_ADMIN_USERS"] = ",".join(f"loadtest-t89:t89-{i}" for i in ADMIN_IDS)
    out = Path(a.out) if a.out else BASE / "raw" / f"{datetime.now():%Y%m%d-%H%M}-{a.limits}" / "server"
    save({**load(), "out": str(out), "evidence": h.posix(out / "evidence"), "limits": a.limits})
    stop = threading.Event()
    threading.Thread(target=start_watch_when_app_runs, args=(stop,), daemon=True).start()
    ns = argparse.Namespace(db_latency_ms=a.db_latency_ms, bind_ip=a.bind_ip, out=str(out), jar="")
    try:
        t16.cmd_up(ns)
    finally:
        stop.set()
    seed = dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1",
              check=False, input=(HERE / "seed_extra.sql").read_text(encoding="utf-8"), timeout=600)
    (out / "seed-extra-output.txt").write_text((seed.stdout or "") + (seed.stderr or ""), encoding="utf-8")
    if seed.returncode != 0:
        raise SystemExit(f"seed_extra 실패: {out / 'seed-extra-output.txt'}")
    meta = json.loads((out / "meta.json").read_text(encoding="utf-8"))
    meta["all_features_700"] = {"smoke_only": a.smoke, "limits": a.limits, "limit_values": LIMITS[a.limits], "admin_user_ids": ADMIN_IDS,
                                "override": OVERRIDE.name, "fake": "tools/fake_more.py", "egress_watch": "evidence/egress.jsonl",
                                "seed_extra": "tools/seed_extra.sql"}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    t16.save({**t16.load(), "out": str(out)})
    check_egress(out)
    say(f"준비 끝({a.limits}). 결과 폴더 {out}. 다른 창에서 python {Path(__file__).name} sampler")


def start_watch_when_app_runs(stop):
    """앱 컨테이너가 뜨자마자 egress-watch를 같은 네트워크 이름공간에 붙인다(앱 기동 중 시도도 세려고)."""
    while not stop.is_set():
        r = dc("ps", "-q", "app", check=False)
        if r.stdout.strip():
            dc("up", "-d", "--no-deps", "egress-watch", check=False)
            say("egress-watch 붙임")
            return
        time.sleep(0.5)


def egress_summary(out):
    p = Path(out) / "evidence" / "egress-summary.json"
    return json.loads(p.read_text(encoding="utf-8")) if p.exists() else None


def check_egress(out):
    s = egress_summary(out)
    if s is None:
        say("바깥 연결 요약이 아직 없다(10초마다 씀)")
        return None
    if s["egress_attempts"]:
        say(f"!!! 바깥으로 나가려 한 연결 {s['egress_attempts']}건: {s['egress_by_dst']}. 측정을 멈추고 알린다")
        (Path(out) / "EGRESS-ALERT.txt").write_text(json.dumps(s, ensure_ascii=False, indent=1), encoding="utf-8")
    return s["egress_attempts"]


def netstat(container="trova-t89-app-1"):
    r = subprocess.run(["docker", "exec", container, "cat", "/proc/net/netstat", "/proc/net/snmp"], capture_output=True, text=True,
                       check=False, timeout=20)
    sys.path.insert(0, str(SPLIT))
    from run_local import parse_netstat  # T16(#702) 파서
    return parse_netstat(r.stdout) if r.returncode == 0 else {}


PROC_NAMES = ("java", "python", "node", "gradle", "qemu-system-x86_64", "emulator", "k6", "docker", "vmmem", "chrome", "msedge",
              "code", "claude")


def win_procs():
    """윈도우 프로그램 기록(#698 7.1 교훈): 측정과 관계있는 이름은 그대로, 나머지는 '기타'로 묶은 누적 CPU 초."""
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-Command",
                            "Get-Process | Select-Object ProcessName,CPU | ConvertTo-Json -Compress"],
                           capture_output=True, text=True, timeout=30)
        rows = json.loads(r.stdout or "[]")
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return {}
    agg = {}
    for x in rows:
        name = (x.get("ProcessName") or "").lower()
        key = next((n for n in PROC_NAMES if name.startswith(n)), "기타")
        agg[key] = round(agg.get(key, 0) + (x.get("CPU") or 0), 1)
    return agg


def side_watch(out, stop):
    """2초마다 연결 대기열 넘침 카운터, 10초마다 프로그램 기록·바깥 연결 확인."""
    with open(Path(out, "netstat.jsonl"), "a", encoding="utf-8") as nf, open(Path(out, "win-procs.log"), "a", encoding="utf-8") as pf:
        k = 0
        while not stop.is_set():
            ns = netstat()
            keep = {x: ns.get(x) for x in ("TcpExt.ListenOverflows", "TcpExt.ListenDrops", "Tcp.ActiveOpens", "Tcp.PassiveOpens",
                                           "Tcp.RetransSegs", "Tcp.AttemptFails")}
            nf.write(json.dumps({"t": round(time.time(), 1), **keep}) + "\n")
            nf.flush()
            if k % 5 == 0:
                pf.write(json.dumps({"t": round(time.time(), 1), "cpu_s": win_procs()}, ensure_ascii=False) + "\n")
                pf.flush()
                check_egress(out)
            k += 1
            stop.wait(2)


def cmd_sampler(a):
    out = load().get("out")
    if not out:
        raise SystemExit("up을 먼저 하세요")
    stop = threading.Event()
    threading.Thread(target=side_watch, args=(out, stop), daemon=True).start()
    dbw = subprocess.Popen([sys.executable, str(HERE / "verify_db.py"), "--watch", "5", "--tag", "watch",
                            "--out", str(Path(out) / "db-snapshots.jsonl")])
    try:
        t16.cmd_sampler(a)
    finally:
        stop.set()
        dbw.terminate()


def cmd_db_check(a):
    out = load().get("out")
    subprocess.run([sys.executable, str(HERE / "verify_db.py"), "--tag", a.tag, "--out", str(Path(out) / "db-checks.jsonl")]
                   + (["--expect", a.expect] if a.expect else []), check=False)


def compose_placeholders():
    """up 밖의 compose 명령(down·logs)이 덧붙임 변수 없이도 돌게 자리값을 채운다(이미 정한 값이 이긴다)."""
    for k, v in {"T700_PRIVATE_ENV": str(PRIVATE / "private.env"), "T700_ADMIN_USERS": "x", "T700_JWT_SECRET": "x",
                 **LIMITS["prod"]}.items():
        os.environ.setdefault(k, v)


def cmd_down(a):
    compose_placeholders()
    out = load().get("out")
    if out:
        check_egress(out)
        logs = dc("logs", "--no-color", "app", check=False, timeout=300)
        lines = [x for x in (logs.stdout or "").splitlines() if " WARN " in x or " ERROR " in x or "Exception" in x]
        Path(out, "app-warn-error.txt").write_text("\n".join(lines[-5000:]), encoding="utf-8")
        ml = dc("logs", "--no-color", "mock", check=False, timeout=120)
        Path(out, "mock.log").write_text((ml.stdout or "")[-20000:], encoding="utf-8")
    t16.cmd_down(a)
    if out:
        for p in [Path(out, "netstat.jsonl"), Path(out, "evidence", "egress.jsonl"), Path(out, "db-snapshots.jsonl")]:
            t16.gz(p)


def cmd_smoke(a):
    subprocess.run([sys.executable, str(HERE / "smoke.py")] + (["--only", a.only] if a.only else []), check=False)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("--ref", default="ae9a79c8")
    b.add_argument("--save-as", default="")
    u = sub.add_parser("up")
    u.add_argument("--limits", choices=sorted(LIMITS), required=True)
    u.add_argument("--db-latency-ms", type=int, default=31)
    u.add_argument("--bind-ip", default="0.0.0.0")
    u.add_argument("--out", default="")
    u.add_argument("--smoke", action="store_true", help="도구 확인용(측정 아님). 남은 메모리 조건을 낮춘다")
    sub.add_parser("sampler")
    c = sub.add_parser("db-check")
    c.add_argument("--tag", required=True)
    c.add_argument("--expect", default="")
    sub.add_parser("down")
    s = sub.add_parser("smoke")
    s.add_argument("--only", default="")
    a = p.parse_args()
    if a.cmd == "build":  # 이미지 빌드는 덧붙임 값을 쓰지 않는다. compose 문법만 맞추는 자리값
        for k, v in {"T700_PRIVATE_ENV": str(t16.T89 / "secrets.fake.env"), "T700_ADMIN_USERS": "x", "T700_JWT_SECRET": "x",
                     **LIMITS["prod"]}.items():
            os.environ.setdefault(k, v)
    {"build": t16.cmd_build, "up": cmd_up, "sampler": cmd_sampler, "db-check": cmd_db_check, "down": cmd_down,
     "smoke": cmd_smoke}[a.cmd](a)


if __name__ == "__main__":
    main()

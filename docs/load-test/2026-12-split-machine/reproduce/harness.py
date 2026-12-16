"""T89 Windows 시험 서버 도구(표준 라이브러리만). compose 프로젝트 trova-t89만 다룬다. 다른 compose 프로젝트·컨테이너는 건드리지 않는다.

  python harness.py build [--yt-dlp-version X]          JAR(./gradlew bootJar)와 앱 이미지
  python harness.py up --config a|b --external real|fake [--google-cap N] [--db-latency-ms N] [--seed prod10x|t88] [--users N ...]
                                                         띄우기 → 앱 UP 확인 → seed → meta.json
  python harness.py latency on --ms 31 | latency off     DB 앞 지연(toxiproxy) 켜고 끄기
  python harness.py check [--users 1] [--duration 120s]  이 노트북 안에서 k6(Docker)로 T91 flow.js 확인 실행(분석·대안 찾기 0)
  python harness.py status                               앱 health, 관문(Gemini 정지·Google 상한), 컨테이너
  python harness.py down                                 이 프로젝트만 내림(볼륨 포함)

결과는 --out(기본 docs/load-test/2026-12-split-machine/raw/<시각>-<구성>-<외부>)에 남는다. 마지막 up의 폴더는 레포 밖
상태 파일(%LOCALAPPDATA%/trova-t89/current.json)에 적어 두고 check·sampler가 이어 쓴다.
비밀값: real 모드는 reproduce/secrets.env(gitignore)만 읽는다. 이름만 확인하고 값은 출력·기록하지 않는다.
"""
import argparse
import hashlib
import json
import os
import platform
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
BASE_DIR = HERE.parent
PROJECT = "trova-t89"
APP_PORT = 18080
TOXI = "http://127.0.0.1:19385"
TOXI_CONTAINER = f"{PROJECT}-toxiproxy-1"
GATE = "http://127.0.0.1:19383"
K6_IMAGE = "grafana/k6:0.54.0"
SECRET_NAMES = {"GEMINI_API_KEY", "KAKAO_REST_API_KEY", "GOOGLE_PLACES_API_KEY"}
STATE_DIR = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "trova-t89"
JAR = REPO / "build" / "libs" / "trova-backend-0.0.1-SNAPSHOT.jar"
SEED_KEYS = ("users", "pool", "extra_places", "saved_per_user", "bookmarks_per_user", "extra_trips", "extra_jobs")
# seed 크기 프리셋. prod10x는 운영 행 수(pg_stat_user_tables n_live_tup, 2026-12-15)의 10배다(README 표).
# 사용자 750 · 여행 131→1310 · 장소 2624→26240 · 사진 30→300 · 저장 장소 3105→31050 · 분석 작업 617→6170 · 북마크 512→5120.
PRESETS = {
    "t88": {"users": 300, "pool": 40, "extra_places": 20000, "saved_per_user": 10, "bookmarks_per_user": 5,
            "extra_trips": 0, "extra_jobs": 0},
    "prod10x": {"users": 750, "pool": 60, "extra_places": 26180, "saved_per_user": 41, "bookmarks_per_user": 7,
                "extra_trips": 559, "extra_jobs": 5420},
}


def seed_args(a):
    """프리셋 값에 따로 준 인수(--users 등)를 덮어쓴다."""
    values = dict(PRESETS[a.seed])
    for key in SEED_KEYS:
        if getattr(a, key, None) is not None:
            values[key] = getattr(a, key)
    return values


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [harness] {msg}", flush=True)


def posix(p):
    return str(Path(p).resolve()).replace("\\", "/")


def compose_cmd(config, external):
    return ["docker", "compose", "-f", str(HERE / "compose.yml"), "-p", PROJECT,
            "--env-file", str(HERE / "configs" / f"{config}.env"),
            "--env-file", str(HERE / "configs" / f"external-{external}.env")]


def run(cmd, env=None, check=True, timeout=1800, capture=False):
    r = subprocess.run(cmd, env=env, timeout=timeout, text=True, encoding="utf-8", errors="replace",
                       capture_output=capture)
    if check and r.returncode != 0:
        tail = ((r.stderr or "") + (r.stdout or ""))[-1500:] if capture else ""
        raise SystemExit(f"명령 실패({r.returncode}): {' '.join(cmd[:4])} ... {tail}")
    return r


def http(method, url, body=None, timeout=5):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        return e.code, None
    except (urllib.error.URLError, OSError, ValueError):
        return 0, None


def load_state():
    path = STATE_DIR / "current.json"
    if not path.exists():
        raise SystemExit("up을 먼저 하세요(현재 실행 정보 없음)")
    return json.loads(path.read_text(encoding="utf-8"))


def check_secrets(path):
    """이름만 확인한다. 값은 비었는지만 보고 출력하지 않는다."""
    if not path.exists():
        raise SystemExit(f"real 모드에는 {path.name}이 필요합니다(secrets.env.example 참고). 키 파일이 없으면 매니저에게 묻습니다.")
    names, empty = set(), []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        name, _, value = line.partition("=")
        names.add(name.strip())
        if not value.strip():
            empty.append(name.strip())
    if names - SECRET_NAMES:
        raise SystemExit(f"secrets.env에 허용되지 않은 이름: {sorted(names - SECRET_NAMES)}")
    if SECRET_NAMES - names or empty:
        raise SystemExit(f"secrets.env에 빠졌거나 빈 이름: {sorted((SECRET_NAMES - names) | set(empty))}")


def make_certs(cert_dir):
    if (cert_dir / "ext.pem").exists():
        return
    cert_dir.mkdir(parents=True, exist_ok=True)
    san = ("subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:maps.googleapis.com,"
           "DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test")
    run(["docker", "run", "--rm", "-v", f"{posix(cert_dir)}:/certs", "trova-t89-app",
         "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "7",
         "-keyout", "/certs/ext.key", "-out", "/certs/ext.pem", "-subj", "/CN=t89-external",
         "-addext", san, "-addext", "basicConstraints=critical,CA:FALSE",
         "-addext", "extendedKeyUsage=serverAuth"], capture=True)
    run(["docker", "run", "--rm", "-v", f"{posix(cert_dir)}:/certs", "trova-t89-app", "chmod", "644",
         "/certs/ext.key", "/certs/ext.pem"], capture=True)


def toxic_cli_cmds(ms):
    """컨테이너 안 toxiproxy-cli로 지연을 지우고(그리고 ms가 있으면 다시 넣는) 명령. 호스트 포트가 안 열릴 때 쓴다(T93).
    toxiproxy-cli(urfave/cli)는 옵션을 프록시 이름보다 앞에 둬야 읽는다."""
    base = ["docker", "exec", TOXI_CONTAINER, "/toxiproxy-cli"]
    cmds = [base + ["toxic", "remove", "--toxicName", "latency", "pg"]]
    if ms:
        cmds.append(base + ["toxic", "add", "--type", "latency", "--toxicName", "latency", "--downstream",
                            "--attribute", f"latency={int(ms)}", "--attribute", "jitter=0", "pg"])
    return cmds


def toxic_via_cli(ms, runner=None):
    """지운 뒤 inspect로 실제 상태를 확인한다. 컨테이너가 없거나 exec가 실패하면 멈춰서 meta.json에 틀린 지연이 남지 않게 한다(T96)."""
    runner = runner or run
    remove, *add = toxic_cli_cmds(ms)
    runner(remove, check=False, capture=True)  # 지연이 없으면 실패한다. 결과는 아래 inspect로 확인한다
    for cmd in add:
        r = runner(cmd, check=False, capture=True)
        if r.returncode != 0:
            raise SystemExit(f"toxiproxy-cli 지연 추가 실패({r.returncode}): {(r.stderr or r.stdout or '')[-300:]}")
    inspect = runner(["docker", "exec", TOXI_CONTAINER, "/toxiproxy-cli", "inspect", "pg"], check=False, capture=True)
    out = (inspect.stdout or "").strip()
    # toxiproxy-cli 2.12.0은 docker exec처럼 TTY가 없으면 toxic이 없을 때 아무것도 찍지 않는다.
    # 그래서 종료 코드 0에 빈 출력은 지연 없음이다. 종료 코드가 0이 아니면(컨테이너 없음 포함) 멈춘다.
    if inspect.returncode != 0:
        raise SystemExit(f"toxiproxy-cli inspect 실패({inspect.returncode}): {(inspect.stderr or inspect.stdout or '')[-300:]}")
    if ms and f"latency={int(ms)}" not in out:
        raise SystemExit(f"toxiproxy-cli inspect에 latency={int(ms)}이 없다: {out[-300:] or '(빈 출력)'}")
    if not ms and "type=latency" in out:
        raise SystemExit(f"toxiproxy-cli로 지연을 지우지 못했다: {out[-300:]}")
    return {"via": "toxiproxy-cli", "latency_ms": int(ms), "inspect": out[-500:]}


def toxic(ms):
    """DB 앞 지연을 ms로 맞춘다(0이면 끔). 호스트 포트(19385)로 먼저 하고, 닿지 않으면(상태 0) 컨테이너 안 CLI로 한다."""
    status, _ = http("GET", f"{TOXI}/proxies/pg/toxics")
    if status == 0:
        say(f"toxiproxy 포트({TOXI})에 닿지 않아 컨테이너 안 toxiproxy-cli로 바꾼다")
        return toxic_via_cli(ms)
    http("DELETE", f"{TOXI}/proxies/pg/toxics/latency")
    if ms:
        status, _ = http("POST", f"{TOXI}/proxies/pg/toxics",
                         {"name": "latency", "type": "latency", "stream": "downstream", "attributes": {"latency": int(ms), "jitter": 0}})
        if status != 200:
            raise SystemExit(f"toxiproxy 지연 추가 실패({status})")
    status, data = http("GET", f"{TOXI}/proxies/pg/toxics")
    return data if status == 200 else None


def docker_facts():
    r = run(["docker", "info", "--format", "{{json .}}"], capture=True, check=False)
    try:
        info = json.loads(r.stdout)
    except ValueError:
        return {}
    return {k: info.get(k) for k in ("ServerVersion", "KernelVersion", "OperatingSystem", "NCPU", "MemTotal")}


def wslconfig():
    path = Path.home() / ".wslconfig"
    return path.read_text(encoding="utf-8") if path.exists() else None


def cmd_build(a):
    say("JAR 빌드(bootJar)")
    gradle = REPO / ("gradlew.bat" if os.name == "nt" else "gradlew")
    run([str(gradle), "--no-daemon", "-q", "bootJar"], timeout=1800)
    say("앱 이미지 빌드")
    env = dict(os.environ, CERT_DIR=".", GATE_STATE_DIR=".", EVIDENCE_DIR=".", SECRETS_FILE=str(HERE / "secrets.fake.env"))
    cmd = compose_cmd("a", "fake") + ["build"]
    if a.yt_dlp_version:
        cmd += ["--build-arg", f"YT_DLP_VERSION={a.yt_dlp_version}"]
    run(cmd + ["app"], env=env)


def cmd_up(a):
    if not JAR.exists():
        raise SystemExit("JAR가 없습니다. harness.py build를 먼저 하세요")
    label = f"{datetime.now():%Y%m%d-%H%M}-{a.config}-{a.external}" + (f"-db{a.db_latency_ms}ms" if a.db_latency_ms else "")
    out = Path(a.out) if a.out else BASE_DIR / "raw" / label
    if out.exists() and any(out.iterdir()):
        raise SystemExit(f"결과 폴더가 비어 있지 않습니다: {out}")
    (out / "evidence").mkdir(parents=True, exist_ok=True)
    (out / "gate").mkdir(exist_ok=True)
    private = STATE_DIR / label
    cert_dir = private / "certs"
    secrets = HERE / ("secrets.env" if a.external == "real" else "secrets.fake.env")
    if a.external == "real":
        check_secrets(secrets)
    base = compose_cmd(a.config, a.external)
    if run(base + ["ps", "-a", "-q"], capture=True, check=False).stdout.strip():
        raise SystemExit("trova-t89 컨테이너가 이미 있습니다. harness.py down 뒤 다시 하세요")
    make_certs(cert_dir)
    env = dict(os.environ, CERT_DIR=posix(cert_dir), GATE_STATE_DIR=posix(out / "gate"), EVIDENCE_DIR=posix(out / "evidence"),
               SECRETS_FILE=posix(secrets), BIND_IP=a.bind_ip, GOOGLE_CAP=str(a.google_cap))
    say(f"기반 서비스 올림(구성 {a.config}, 외부 {a.external}, Google 상한 {a.google_cap})")
    run(base + ["up", "-d", "--wait", "db", "toxiproxy", "kafka", "gate", "mock", "pg-exporter", "prometheus"], env=env, timeout=900)
    toxics = toxic(a.db_latency_ms)
    say(f"DB 지연 {a.db_latency_ms}ms")
    started = time.time()
    run(base + ["up", "-d", "--no-deps", "app"], env=env)
    for i in range(150):
        status, data = http("GET", f"http://127.0.0.1:{APP_PORT}/actuator/health", timeout=3)
        if status == 200 and data and data.get("status") == "UP":
            break
        state = run(base + ["ps", "-a", "--format", "{{.State}}", "app"], env=env, capture=True, check=False).stdout.strip()
        if state and state not in ("running", "created", "restarting"):
            run(base + ["logs", "--tail", "60", "app"], env=env, check=False)
            raise SystemExit(f"앱이 기동 중 멈춤(상태 {state})")
        time.sleep(2)
    else:
        raise SystemExit("앱이 300초 안에 UP이 되지 않음")
    boot_s = round(time.time() - started, 1)
    sizes = seed_args(a)
    say(f"앱 UP({boot_s}초). seed {a.seed} {sizes}")
    seed_vars = [x for key in SEED_KEYS for x in ("-v", f"{key}={sizes[key]}")]
    seed = run(base + ["exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-X", "-q", "-At", *seed_vars,
                       "-f", "/seed/seed.sql"], env=env, capture=True, check=False, timeout=1800)
    (out / "seed-output.txt").write_text((seed.stdout or "") + (seed.stderr or ""), encoding="utf-8")
    if seed.returncode != 0:
        raise SystemExit(f"seed 실패: {out / 'seed-output.txt'}")
    seeded = dict(line.split("|", 1) for line in seed.stdout.splitlines() if "|" in line)
    yt = run(base + ["exec", "-T", "app", "yt-dlp", "--version"], env=env, capture=True, check=False).stdout.strip()
    ffmpeg = run(base + ["exec", "-T", "app", "sh", "-c", "ffmpeg -version | head -1"], env=env, capture=True, check=False).stdout.strip()
    head = run(["git", "-C", str(REPO), "rev-parse", "HEAD"], capture=True, check=False).stdout.strip()
    config = dict(line.split("=", 1) for line in (HERE / "configs" / f"{a.config}.env").read_text(encoding="utf-8").splitlines()
                  if line and not line.startswith("#"))
    meta = {
        "label": label, "started": datetime.now().isoformat(timespec="seconds"), "config": config, "external": a.external,
        "google_cap": a.google_cap, "db_latency_ms": a.db_latency_ms, "toxics": toxics, "app_boot_s": boot_s,
        "seed": seeded, "seed_preset": a.seed, "seed_args": sizes,
        "git_head": head, "jar_sha256_16": hashlib.sha256(JAR.read_bytes()).hexdigest()[:16],
        "yt_dlp": yt, "ffmpeg": ffmpeg, "docker": docker_facts(), "wslconfig": wslconfig(),
        "host": {"platform": platform.platform(), "processor": platform.processor(), "logical_cpus": os.cpu_count()},
        "bind": f"{a.bind_ip}:{APP_PORT}",
    }
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    (STATE_DIR / "current.json").write_text(json.dumps({"out": str(out), "private": str(private), "config": a.config,
                                                        "external": a.external, "users": sizes["users"],
                                                        "crowd_trip_id": seeded.get("crowd_trip_id"),
                                                        "crowd_trip_place_id": seeded.get("crowd_trip_place_id")}),
                                            encoding="utf-8")
    say(f"준비 끝. 결과 폴더 {out}. 몰림 여행 {seeded.get('crowd_trip_id')}, 장소 {seeded.get('crowd_trip_place_id')}")


def cmd_latency(a):
    ms = a.ms if a.mode == "on" else 0
    if a.mode == "on" and not ms:
        raise SystemExit("latency on에는 --ms가 필요합니다")
    toxics = toxic(ms)
    record_latency(ms, toxics)
    print(json.dumps(toxics, ensure_ascii=False))


def record_latency(ms, toxics, state_dir=None):
    """떠 있는 채로 바꾼 지연을 마지막 up의 meta.json에 남긴다. T92 main-a-fake-lat31b는 지연을 손으로 넣어
    meta.json이 db_latency_ms 0으로 남았다(그 회차는 results.md에 31ms라고 따로 적음)."""
    path = Path(state_dir or STATE_DIR) / "current.json"
    if not path.exists():
        return
    meta_path = Path(json.loads(path.read_text(encoding="utf-8"))["out"]) / "meta.json"
    if not meta_path.exists():
        return
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    meta["db_latency_ms"] = ms
    meta["toxics"] = toxics
    meta.setdefault("latency_changes", []).append({"at": datetime.now().isoformat(timespec="seconds"), "ms": ms})
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")


def cmd_check(a):
    st = load_state()
    out = Path(st["out"])
    private = Path(st["private"]) / "k6"
    private.mkdir(parents=True, exist_ok=True)
    run([sys.executable, str(HERE / "make_tokens.py"), "--users", str(st["users"]), "--out", str(private / "tokens.json")])
    label = f"check-u{a.users}"
    say(f"확인 실행 {label} {a.duration}(분석 0, 대안 찾기 0, SSE 60%)")
    r = run(["docker", "run", "--rm", "--add-host", "host.docker.internal:host-gateway",
             "-v", f"{posix(REPO / 'docs' / 'load-test')}:/lt:ro", "-v", f"{posix(out)}:/out", "-v", f"{posix(private)}:/private:ro",
             K6_IMAGE, "run", "--quiet",
             "-e", f"BASE=http://host.docker.internal:{APP_PORT}", "-e", "TOKENS=/private/tokens.json", "-e", "OUT=/out",
             "-e", f"USERS={a.users}", "-e", f"DURATION={a.duration}", "-e", f"LABEL={label}", "-e", "RAMP_S=0",
             "-e", "SHARE_RATIO=0", "-e", "ALT_RATIO=0",
             "/lt/2026-12-15-prod-capacity/reproduce/flow.js"], capture=True, check=False, timeout=900)
    (out / f"k6-{label}.log").write_text((r.stdout or "") + (r.stderr or ""), encoding="utf-8")
    print((r.stdout or "").strip().splitlines()[-1:] or r.stderr[-800:])
    if r.returncode != 0:
        raise SystemExit(f"k6 종료 코드 {r.returncode}")


def cmd_status(a):
    print("app health:", http("GET", f"http://127.0.0.1:{APP_PORT}/actuator/health")[1])
    print("gate:", json.dumps(http("GET", f"{GATE}/status")[1], ensure_ascii=False))
    print("db toxics:", json.dumps(http("GET", f"{TOXI}/proxies/pg/toxics")[1]))
    run(["docker", "compose", "-p", PROJECT, "ps", "--format", "table {{.Service}}\t{{.State}}\t{{.Ports}}"], check=False)


def cmd_down(a):
    say("trova-t89 내림(볼륨 포함)")
    env = dict(os.environ, CERT_DIR=".", GATE_STATE_DIR=".", EVIDENCE_DIR=".", SECRETS_FILE=str(HERE / "secrets.fake.env"))
    run(compose_cmd("a", "fake") + ["down", "-v", "--remove-orphans"], env=env, check=False)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("--yt-dlp-version", default="")
    u = sub.add_parser("up")
    u.add_argument("--config", choices=["a", "b"], required=True)
    u.add_argument("--external", choices=["real", "fake"], default="real")
    u.add_argument("--google-cap", type=int, default=0, help="관문 Google 누적 상한(이번 달 남은 무료 양 안)")
    u.add_argument("--db-latency-ms", type=int, default=0, help="DB 앞 지연. 운영 Supabase 왕복 31.5ms(2026-11-04) → 31")
    u.add_argument("--bind-ip", default="0.0.0.0", help="앱 포트를 열 주소. 맥 접속 없이 확인만 할 때는 127.0.0.1")
    u.add_argument("--out", default="")
    u.add_argument("--seed", choices=sorted(PRESETS), default="prod10x",
                   help="seed 크기 프리셋. prod10x = 운영 행 수 10배(2026-12-15), t88 = 예전 T88 규모")
    for key in SEED_KEYS:
        u.add_argument("--" + key.replace("_", "-"), type=int, default=None, help="프리셋 값 덮어쓰기")
    lat = sub.add_parser("latency")
    lat.add_argument("mode", choices=["on", "off"])
    lat.add_argument("--ms", type=int, default=0)
    c = sub.add_parser("check")
    c.add_argument("--users", type=int, default=1)
    c.add_argument("--duration", default="120s")
    sub.add_parser("status")
    sub.add_parser("down")
    a = p.parse_args()
    {"build": cmd_build, "up": cmd_up, "latency": cmd_latency, "check": cmd_check, "status": cmd_status, "down": cmd_down}[a.cmd](a)


if __name__ == "__main__":
    main()

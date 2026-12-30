"""두 서버 중복 처리 시험(#715) 실행기. 표준 라이브러리만 쓴다. Windows 도커(Docker Desktop)에서 돌렸다.

    python run_dedup.py up --servers 2 --label two      # 기반(DB·Kafka·가짜 외부 API)과 앱 1~2대, 감시 컨테이너를 띄우고 사용자를 넣는다
    python run_dedup.py run --phases s1,m1,m2 --rounds 10   # 시험(아래). 먼저 호스트 CPU가 1분 동안 30% 아래인지 본다
    python run_dedup.py collect                          # 앱 로그·DB·가짜 서버 기록을 모으고 count_dedup.py로 센다
    python run_dedup.py down                             # 이 시험이 띄운 compose 프로젝트(trova-t715)만 멈추고 지운다

시험(phase)
- s1: 서로 다른 링크 20개를 서로 다른 사용자가 두 서버에 번갈아 넣는다.
- m1: 링크 20개마다 서로 다른 사용자 두 명이 같은 링크를 동시에 넣는다(두 대면 한 명은 app1, 한 명은 app2).
      끝난 뒤 링크 1~5는 같은 사용자가 같은 링크를 다시 넣고(새 작업이 생기지 않아야 정상), 6~10은 다시 분석하기(reanalyze)로 넣는다.
- m2: 회차마다 링크 4개를 m1처럼 넣고, 처음 분석을 시작한 서버를 강제 종료(SIGKILL)한다. 남은 서버가 이어받는지 보고,
      이어받았거나 2분이 지나면 종료한 서버를 다시 띄운다(재시작하는 운영 환경을 흉내). 회차의 작업이 모두 끝나거나 13분이 지나면 다음 회차.
      한 대일 때는 종료 5초 뒤 다시 띄운다(Kafka가 다시 배달하는지 비교).
결과는 ../raw/<label>/에 쓴다. 인증서는 레포 밖(~/.trova-t715)에 둔다. 토큰은 메모리에서만 만든다(격리용 JWT 비밀값, 운영 값 아님).
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import random
import string
import subprocess
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
RAW = HERE.parent / "raw"
PRIVATE = Path.home() / ".trova-t715"
PROJECT = "trova-t715"
PORTS = {"app1": 18171, "app2": 18172}
MOCK = 18179
USERS = 120
SECRET = b"isolated-t89-split-secret-never-production-123456789"
GROUP = "trova-share-jobs"


def say(msg):
    print(f"[{datetime.now():%H:%M:%S}] {msg}", flush=True)


def posix(p):
    return str(p).replace("\\", "/")


def state():
    return json.loads((PRIVATE / "current.json").read_text(encoding="utf-8"))


def out_dir():
    return Path(state()["out"])


def env_for(out):
    return dict(os.environ, CERT_DIR=posix(PRIVATE / "certs"), SHARED_DIR=posix(out / "shared"),
                EVIDENCE_DIR=posix(out / "evidence"))


def compose(*args, out=None, capture=False, check=True, timeout=900):
    out = out or out_dir()
    cmd = ["docker", "compose", "-p", PROJECT, "-f", str(HERE / "compose.yml"), *args]
    r = subprocess.run(cmd, env=env_for(out), capture_output=capture, text=True, encoding="utf-8", errors="replace",
                       timeout=timeout)
    if check and r.returncode != 0:
        raise SystemExit(f"실패: {' '.join(args)}\n{(r.stderr or '')[-2000:]}")
    return r


def psql(sql, out=None):
    r = compose("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-X", "-q", "-At", "-c", sql,
                out=out, capture=True)
    return r.stdout.strip()


def http(method, url, body=None, token=None, timeout=15):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, None
    except (urllib.error.URLError, OSError, TimeoutError) as e:
        return 0, {"error": type(e).__name__}


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def token(user_id):
    now = int(time.time())
    head = b64(b'{"alg":"HS256","typ":"JWT"}')
    body = b64(json.dumps({"sub": str(user_id), "iat": now, "exp": now + 12 * 3600}).encode())
    signing = f"{head}.{body}"
    return signing + "." + b64(hmac.new(SECRET, signing.encode(), hashlib.sha256).digest())


APPEND_LOCK = threading.Lock()


def append(name, row):
    # 동시에 넣는 두 스레드가 같은 파일에 쓰면 Windows에서 줄 하나가 사라졌다(첫 본 시험 M1에서 70줄 중 3줄). 잠금 안에서 쓴다.
    with APPEND_LOCK, open(out_dir() / name, "a", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False) + "\n")


def make_certs():
    cert = PRIVATE / "certs"
    if (cert / "ext.pem").exists():
        return
    cert.mkdir(parents=True, exist_ok=True)
    san = ("subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:maps.googleapis.com,"
           "DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test")
    base = ["docker", "run", "--rm", "-v", f"{posix(cert)}:/certs", "trova-t89-app"]
    subprocess.run(base + ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "7", "-keyout",
                           "/certs/ext.key", "-out", "/certs/ext.pem", "-subj", "/CN=t715-external", "-addext", san,
                           "-addext", "basicConstraints=critical,CA:FALSE", "-addext", "extendedKeyUsage=serverAuth"],
                   check=True, capture_output=True)
    subprocess.run(base + ["chmod", "644", "/certs/ext.key", "/certs/ext.pem"], check=True, capture_output=True)


def wait_health(server, timeout=600):
    t0 = time.time()
    while time.time() - t0 < timeout:
        status, data = http("GET", f"http://127.0.0.1:{PORTS[server]}/actuator/health", timeout=3)
        if status == 200 and data and data.get("status") == "UP":
            return round(time.time() - t0, 1)
        time.sleep(2)
    raise SystemExit(f"{server}가 {timeout}초 안에 UP이 되지 않음")


def servers():
    return ["app1", "app2"][: state()["servers"]]


def cmd_up(a):
    out = RAW / a.label
    if out.exists() and any(out.iterdir()):
        raise SystemExit(f"결과 폴더가 비어 있지 않습니다: {out}")
    for d in ("shared", "evidence/app1", "evidence/app2", "logs", "db"):
        (out / d).mkdir(parents=True, exist_ok=True)
    if compose("ps", "-a", "-q", out=out, capture=True).stdout.strip():
        raise SystemExit("trova-t715 컨테이너가 이미 있습니다. down 뒤 다시 하세요")
    make_certs()
    PRIVATE.mkdir(parents=True, exist_ok=True)
    (PRIVATE / "current.json").write_text(json.dumps({"out": str(out), "servers": a.servers, "label": a.label}),
                                          encoding="utf-8")
    say(f"기반 올림(DB·Kafka·가짜 외부 API), 서버 {a.servers}대")
    compose("up", "-d", "--wait", "db", "kafka", "mock", out=out)
    names = servers()
    boot = {}
    for s in names:
        compose("up", "-d", "--no-deps", s, out=out)
        boot[s] = wait_health(s)
        compose("up", "-d", "--no-deps", "egress" + s[-1], out=out)
        say(f"{s} UP({boot[s]}초), 감시 붙임")
    psql(f"INSERT INTO users(id, provider, provider_user_id, nickname, created_at) SELECT n, 'loadtest-t715', 't715-' || n, "
         f"'t715-' || n, now() FROM generate_series(1, {USERS}) n")
    head = subprocess.run(["git", "-C", str(REPO), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    jar = REPO / "build" / "libs" / "trova-backend-0.0.1-SNAPSHOT.jar"
    meta = {"label": a.label, "servers": a.servers, "started": datetime.now().isoformat(timespec="seconds"),
            "git_head": head, "jar_sha256_16": hashlib.sha256(jar.read_bytes()).hexdigest()[:16], "boot_s": boot,
            "fake_pipeline_seconds": os.environ.get("FAKE_PIPELINE_SECONDS", "10"), "users": USERS}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    time.sleep(5)
    snapshot_groups("after-up")
    say(f"준비 끝: {out}")


def snapshot_groups(tag):
    r = compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:9092",
                "--describe", "--group", GROUP, "--members", "--verbose", capture=True, check=False)
    o = compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:9092",
                "--describe", "--group", GROUP, capture=True, check=False)
    # 소비자 HOST(내부망 주소)가 어느 서버인지 함께 남긴다(다시 띄우면 주소가 바뀔 수 있다).
    ips = []
    for s in ("app1", "app2"):
        i = subprocess.run(["docker", "inspect", "-f", "{{range $k, $v := .NetworkSettings.Networks}}{{$k}}={{$v.IPAddress}} {{end}}",
                            f"{PROJECT}-{s}-1"], capture_output=True, text=True)
        ips.append(f"{s}: {i.stdout.strip() or '없음'}")
    with open(out_dir() / "groups.txt", "a", encoding="utf-8") as f:
        f.write(f"\n===== {tag} {datetime.now().isoformat(timespec='seconds')} =====\n" + "\n".join(ips) +
                f"\n{r.stdout}{r.stderr}\n{o.stdout}{o.stderr}\n")
    return r.stdout


def host_cpu():
    return host_usage()[0]


def host_usage():
    """(CPU %, 남은 메모리 MiB)."""
    r = subprocess.run(["powershell", "-NoProfile", "-Command",
                        "$c=(Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average; "
                        "$m=[int]((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory/1024); \"$c $m\""],
                       capture_output=True, text=True)
    try:
        c, m = r.stdout.split()
        return float(c), int(m)
    except ValueError:
        return None, None


class CpuLog(threading.Thread):
    """시험 중 호스트 CPU를 5초마다, 컨테이너 CPU·메모리를 30초마다 cpu.jsonl에 남긴다."""

    def __init__(self):
        super().__init__(daemon=True)
        self.stop = threading.Event()

    def run(self):
        last_stats = 0
        while not self.stop.is_set():
            c, m = host_usage()
            row = {"at": time.time(), "host_cpu": c, "host_free_mib": m}
            if time.time() - last_stats > 30:
                last_stats = time.time()
                r = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}"],
                                   capture_output=True, text=True)
                row["containers"] = [l for l in r.stdout.splitlines() if l.startswith(PROJECT)]
            append("cpu.jsonl", row)
            self.stop.wait(5)


def wait_cpu_quiet(limit=30.0, window=60, give_up=3600):
    t0 = time.time()
    samples = []
    while time.time() - t0 < give_up:
        v = host_cpu()
        samples.append((time.time(), v))
        samples = [s for s in samples if s[0] >= time.time() - window]
        append("cpu-gate.jsonl", {"at": time.time(), "host_cpu": v})
        if time.time() - t0 >= window and samples and all(s[1] is not None and s[1] < limit for s in samples):
            say(f"CPU 1분 동안 {limit}% 아래(최대 {max(s[1] for s in samples)}%) — 시작")
            return
        time.sleep(5)
    raise SystemExit("CPU가 한 시간 동안 조용해지지 않음")


def link(tag, phase, rnd, idx):
    return f"https://www.youtube.com/watch?v={tag}{phase}{rnd:02d}{idx:03d}x"


def submit(phase, rnd, user, url, server, intent, reanalyze=False, barrier=None):
    body = {"url": url}
    if reanalyze:
        body["reanalyze"] = True
    if barrier:
        barrier.wait()
    sent = time.time()
    status, data = http("POST", f"http://127.0.0.1:{PORTS[server]}/api/shares", body, token(user))
    row = {"phase": phase, "round": rnd, "submitted": url, "user": user, "server": server, "intent": intent,
           "status": status, "jobId": (data or {}).get("jobId"), "alreadyAnalyzed": (data or {}).get("alreadyAnalyzed"),
           "sentAt": sent, "ms": int((time.time() - sent) * 1000)}
    append("submissions.jsonl", row)
    return row


def pair(phase, rnd, users, url, targets):
    barrier = threading.Barrier(2)
    rows = [None, None]

    def go(i):
        rows[i] = submit(phase, rnd, users[i], url, targets[i], "first", barrier=barrier)

    ts = [threading.Thread(target=go, args=(i,)) for i in range(2)]
    for t in ts:
        t.start()
    for t in ts:
        t.join()
    return rows


def wait_jobs(job_ids, timeout):
    ids = sorted({j for j in job_ids if j is not None})
    if not ids:
        return True
    t0 = time.time()
    while time.time() - t0 < timeout:
        left = psql(f"SELECT count(*) FROM processing_jobs WHERE id IN ({','.join(map(str, ids))}) "
                    f"AND status IN ('PENDING','PROCESSING')")
        if left == "0":
            return True
        time.sleep(3)
    return False


def runs_since(t):
    d = out_dir() / "shared" / "runs"
    if not d.exists():
        return []
    rows = []
    for f in d.glob("*.json"):
        try:
            r = json.loads(f.read_text(encoding="utf-8"))
        except (ValueError, OSError):
            continue
        if r["at"] >= t:
            rows.append(r)
    return sorted(rows, key=lambda r: r["at"])


def phase_s1(tag):
    names = servers()
    say("S1: 서로 다른 링크 20개")
    t0 = time.time()
    rows = [submit("s1", None, 61 + i, link(tag, "s", 0, i), names[i % len(names)], "first") for i in range(20)]
    ok = wait_jobs([r["jobId"] for r in rows], 900)
    say(f"S1 끝(모두 끝남 {ok}, {round(time.time() - t0)}초)")
    snapshot_groups("after-s1")


def phase_m1(tag):
    names = servers()
    targets = [names[0], names[-1]]
    say(f"M1: 같은 링크 20개를 두 사용자가 동시에({targets})")
    t0 = time.time()
    rows = []
    for i in range(20):
        rows += pair("m1", None, (2 * i + 1, 2 * i + 2), link(tag, "m", 0, i), targets)
        time.sleep(0.3)
    ok = wait_jobs([r["jobId"] for r in rows], 1800)
    say(f"M1 첫 공유 끝(모두 끝남 {ok}, {round(time.time() - t0)}초). 다시 넣기·다시 분석하기")
    more = []
    for i in range(5):
        more.append(submit("m1", None, 2 * i + 1, link(tag, "m", 0, i), targets[-1], "resubmit"))
    for i in range(5, 10):
        more.append(submit("m1", None, 2 * i + 2, link(tag, "m", 0, i), targets[0], "reanalyze", reanalyze=True))
    ok = wait_jobs([r["jobId"] for r in more if r["intent"] == "reanalyze"], 900)
    say(f"M1 끝(모두 끝남 {ok}, {round(time.time() - t0)}초)")
    snapshot_groups("after-m1")


def restart(server):
    # 새 네트워크 이름공간이 생기자마자 감시를 다시 붙인다(두 대 시도 B·C는 UP 뒤에 붙여 기동 중 약 16초를 보지 못했다).
    compose("start", server)
    compose("up", "-d", "--no-deps", "--force-recreate", "egress" + server[-1])
    return wait_health(server)


def phase_m2(tag, rounds):
    names = servers()
    targets = [names[0], names[-1]]
    for rnd in range(1, rounds + 1):
        say(f"M2 회차 {rnd}: 링크 4개를 두 사용자가 동시에 넣고, 처음 분석을 시작한 서버를 강제 종료")
        snapshot_groups(f"m2-{rnd}-before")
        t0 = time.time()
        rows = []
        for i in range(4):
            rows += pair("m2", rnd, (41 + 2 * i, 42 + 2 * i), link(tag, "k", rnd, i), targets)
        victim = None
        while time.time() - t0 < 120 and victim is None:
            starts = [r for r in runs_since(t0) if r["event"] == "start"]
            if starts:
                victim = starts[0]
            else:
                time.sleep(0.2)
        if victim is None:
            say("2분 안에 분석이 시작되지 않음 — 이 회차는 종료 없이 끝낸다")
            append("kills.jsonl", {"phase": "m2", "round": rnd, "server": None, "at": None, "victimJob": None,
                                   "note": "no start in 120s"})
            wait_jobs([r["jobId"] for r in rows], 780)
            continue
        time.sleep(2)  # 분석 도중(가짜 분석 10초 중 약 2초)에 끊는다
        server = victim["server"]
        running = [r for r in runs_since(t0) if r["server"] == server]
        open_jobs = sorted({r["job"] for r in running if r["event"] == "start"} - {r["job"] for r in running if r["event"] == "end"})
        compose("kill", "-s", "SIGKILL", server)
        kill_at = time.time()
        append("kills.jsonl", {"phase": "m2", "round": rnd, "server": server, "at": kill_at, "victimJob": victim["job"],
                               "openJobs": open_jobs})
        say(f"{server} 강제 종료(돌던 작업 {open_jobs})")
        takeover = None
        if len(names) == 2:
            other = [n for n in names if n != server][0]
            while time.time() - kill_at < 120 and takeover is None:
                for r in runs_since(kill_at):
                    if r["event"] == "start" and r["server"] == other and r["job"] in open_jobs:
                        takeover = r["at"] - kill_at
                        break
                time.sleep(0.5)
            snapshot_groups(f"m2-{rnd}-after-kill")
        else:
            time.sleep(5)
        boot = restart(server)
        append("kills.jsonl", {"phase": "m2", "round": rnd, "server": server, "event": "restarted", "at": time.time(),
                               "takeover_s": takeover, "boot_s": boot})
        say(f"이어받기 {takeover}초, {server} 다시 띄움({boot}초)")
        ok = wait_jobs([r["jobId"] for r in rows], 780)
        append("kills.jsonl", {"phase": "m2", "round": rnd, "event": "round-end", "at": time.time(), "allDone": ok,
                               "round_s": round(time.time() - t0)})
        say(f"M2 회차 {rnd} 끝(모두 끝남 {ok}, {round(time.time() - t0)}초)")
        time.sleep(10)
        snapshot_groups(f"m2-{rnd}-end")
        save_now(f"m2-{rnd}")


def save_now(tag):
    """회차·phase가 끝날 때마다 모아 센다. 도중에 멈춰도 끝난 회차의 기록은 남는다."""
    try:
        cmd_collect(None)
        say(f"{tag} 기록 저장")
    except (SystemExit, Exception) as e:  # 저장 실패로 시험을 멈추지 않는다(도커가 꺼졌으면 다음 명령에서 멈춘다)
        c, m = host_usage()
        append("errors.jsonl", {"at": time.time(), "tag": tag, "error": str(e)[:500], "host_cpu": c, "host_free_mib": m})
        say(f"{tag} 기록 저장 실패: {str(e)[:200]}")


def cmd_run(a):
    tag = "".join(random.choice(string.ascii_lowercase) for _ in range(4))
    (out_dir() / f"run-{tag}.txt").write_text(json.dumps(vars(a)), encoding="utf-8")
    if not a.skip_cpu_gate:
        wait_cpu_quiet()
    cpu = CpuLog()
    cpu.start()
    try:
        for p in a.phases.split(","):
            if p == "s1":
                phase_s1(tag)
            elif p == "m1":
                phase_m1(tag)
            elif p == "m2":
                phase_m2(tag, a.rounds)
            save_now(p)
    finally:
        cpu.stop.set()


def video_key(url):
    return "yt:" + url.split("v=", 1)[1] if "v=" in url else None


def cmd_collect(a):
    out = out_dir()
    for s in ("app1", "app2"):
        r = compose("logs", "--no-color", "--no-log-prefix", s, capture=True, check=False)
        (out / "logs" / f"{s}.log").write_text(r.stdout or "", encoding="utf-8")
    jobs = json.loads(psql("SELECT coalesce(json_agg(j ORDER BY id), '[]') FROM (SELECT id, user_id, source_url, status, "
                           "error_message, reused_from_job_id, fresh_analysis_requested, created_at, updated_at "
                           "FROM processing_jobs) j") or "[]")
    for j in jobs:
        j["video_key"] = video_key(j["source_url"])
    (out / "db" / "jobs.json").write_text(json.dumps(jobs, ensure_ascii=False, indent=1), encoding="utf-8")
    places = json.loads(psql("SELECT coalesce(json_object_agg(processing_job_id, n), '{}') FROM "
                             "(SELECT processing_job_id, count(*) n FROM saved_places GROUP BY 1) p") or "{}")
    (out / "db" / "places.json").write_text(json.dumps(places, indent=1), encoding="utf-8")
    results = json.loads(psql("SELECT coalesce(json_object_agg(video_key, n), '{}') FROM "
                              "(SELECT video_key, count(*) n FROM video_analysis_results GROUP BY 1) r") or "{}")
    (out / "db" / "results.json").write_text(json.dumps(results, indent=1), encoding="utf-8")
    # 제출 기록의 링크를 DB의 정식 주소로 맞춘다(앱은 받은 링크를 정식 주소로 바꿔 저장한다).
    canon = {}
    by_id = {str(j["id"]): j for j in jobs}
    subs = [json.loads(l) for l in (out / "submissions.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]
    for s in subs:
        j = by_id.get(str(s.get("jobId")))
        if j:
            canon[s["submitted"]] = j["source_url"]
    # 줄이 사라진 제출(위 잠금 전 기록)은 DB 작업에서 되살린다: 같은 링크의 다른 제출과 같은 phase·회차, intent first.
    # 받은 서버(HTTP)는 알 수 없어 비워 둔다. 세기는 Kafka에서 받은 서버를 로그로 본다.
    seen = {str(s.get("jobId")) for s in subs}
    by_url = {}
    for s in subs:
        by_url.setdefault(canon.get(s["submitted"], s["submitted"]), s)
    for j in jobs:
        if str(j["id"]) not in seen and j["source_url"] in by_url:
            ref = by_url[j["source_url"]]
            subs.append({"phase": ref["phase"], "round": ref.get("round"), "submitted": j["source_url"], "user": j["user_id"],
                         "server": None, "intent": "reanalyze" if j.get("fresh_analysis_requested") else "first",
                         "status": None, "jobId": j["id"], "alreadyAnalyzed": False, "restoredFromDb": True})
    with open(out / "submissions.jsonl", "w", encoding="utf-8") as f:
        for s in subs:
            s["link"] = canon.get(s["submitted"], s["submitted"])
            f.write(json.dumps(s, ensure_ascii=False) + "\n")
    _, stats = http("GET", f"http://127.0.0.1:{MOCK}/__stats")
    (out / "mock-stats.json").write_text(json.dumps(stats, ensure_ascii=False, indent=1), encoding="utf-8")
    snapshot_groups("collect")
    subprocess.run(["python", str(HERE / "count_dedup.py"), str(out)], check=True)
    say(f"모음 끝: {out}")


def cmd_down(a):
    compose("down", "-v", "--remove-orphans", check=False)
    say("trova-t715 내림")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    u = sub.add_parser("up")
    u.add_argument("--servers", type=int, choices=[1, 2], default=2)
    u.add_argument("--label", required=True)
    r = sub.add_parser("run")
    r.add_argument("--phases", default="s1,m1,m2")
    r.add_argument("--rounds", type=int, default=10)
    r.add_argument("--skip-cpu-gate", action="store_true")
    sub.add_parser("collect")
    sub.add_parser("down")
    a = p.parse_args()
    {"up": cmd_up, "run": cmd_run, "collect": cmd_collect, "down": cmd_down}[a.cmd](a)


if __name__ == "__main__":
    main()

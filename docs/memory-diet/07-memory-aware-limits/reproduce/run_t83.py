"""서버 메모리 아끼기 7단계(T83) 본 실험 실행기 — 운영 같은 복제에서 실제 외부 API로 고정 제한의 한계를 찾는다. 표준 라이브러리만.

사용(윈도우 Git Bash는 run_all.sh로 부른다 — 경로·인코딩 환경을 맞춰 준다):
  python run_t83.py preflight                                   # 읽기만: 도커·포트·비밀값 이름·관문 누적·한국 시간
  python run_t83.py smoke --jar <JAR 경로> --out <새 폴더>          # 분석 없음: 조회 + 사진(카카오)만, Gemini 키를 앱에 주지 않음
  python run_t83.py run --plan plans/limit.json --jar before=<JAR> [--jar after=<JAR>] [--order "before after after before"] --out <새 폴더>
  python run_t83.py report <결과 폴더>                             # results.json → summary.md 다시
  python run_t83.py down                                        # 이 프로젝트(trova-memdiet-t83) 컨테이너·볼륨·망만 지움

안전장치(README "안전장치" 절):
- Gemini: 관문(egress_gate.py)이 요청마다 세고, 실험 전체 120(코드 고정 상한)·단계 몫을 넘기 전에 거절한다. 누적은 T83_STATE_DIR/ledger.json.
  단계 시작 전 단계 몫 ≤ 남은 전체 몫인지 확인한다. 감시는 3초마다 관문 상태, 15초마다 복제 DB api_call_logs와 비교(우회 의심이면 멈춤).
- Google: 앱 키는 가짜 자리값 + APP_PHOTOS_GOOGLE_MONTHLY_CAP=0, 관문은 보내지 않고 세기만 한다. 1건이라도 오면 즉시 멈춘다
  (관문 정지 → k6 멈춤 → 앱 컨테이너 kill).
- 시간: Gemini를 쓰는 계획은 한국 시간 01:00~07:00 안에서 시작하고 단계 최대 시간까지 07:00 전에 끝날 때만 단계를 시작한다.
  감시도 07:00을 넘으면 멈춘다. 우회 옵션은 없다.
- 키: secrets.env(gitignore)의 GEMINI_API_KEY·KAKAO_REST_API_KEY만 허용, 값은 출력·기록하지 않는다. 연기 시험은 카카오 줄만 옮긴 임시 파일.
결과: <out>/results.json(단계 행 + 메타)과 summary.md, 표본(cgroup.jsonl·procs.jsonl·gate.jsonl), 회차별 gc.log·앱 로그.
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
sys.path.insert(0, str(HERE))
import t83_safety as safety  # noqa: E402

PROJECT = "trova-memdiet-t83"
COMPOSE = ["docker", "compose", "-f", (HERE / "compose.yml").as_posix(), "-p", PROJECT]
APP_URL = "http://127.0.0.1:19280"
GATE_URL = "http://127.0.0.1:19283"
K6_URL = "http://127.0.0.1:19284"
PROM_URL = "http://127.0.0.1:19287"
# 영상 공유 접수(POST /api/shares) 응답 기다림. 30초였을 때 갓 띄운 JVM에서 넘쳐 jobId를 잃었다(ABBA 1차 r4).
SHARE_POST_TIMEOUT_S = 120
DB_LATENCY_MS = int(os.environ.get("T83_DB_LATENCY_MS", "31"))  # 운영 왕복 31.5ms(ADR 0036)에 가장 가까운 정수
STATE_DIR = Path(os.environ.get("T83_STATE_DIR", str(HERE.parent / "state"))).resolve()
SECRETS = Path(os.environ.get("T83_SECRETS_FILE", str(HERE / "secrets.env"))).resolve()
GATE_SANS = ["generativelanguage.googleapis.com", "places.googleapis.com", "maps.googleapis.com", "dapi.kakao.com"]
CGROUP_FILES = ["/sys/fs/cgroup/memory.current", "/sys/fs/cgroup/memory.max", "/sys/fs/cgroup/memory.peak",
                "/sys/fs/cgroup/memory.stat", "/sys/fs/cgroup/memory.events", "/sys/fs/cgroup/memory.pressure",
                "/sys/fs/cgroup/cpu.stat", "/sys/fs/cgroup/cpu.pressure", "/proc/meminfo", "/proc/pressure/memory"]


def log(*a):
    print(time.strftime("%H:%M:%S"), "[run_t83]", *a, flush=True)


# ---------------------------------------------------------------- 도커·HTTP 도구

def sh(args, env=None, check=True, timeout=900, quiet=False):
    r = subprocess.run(args, env=env, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"명령 실패({r.returncode}): {' '.join(args[:6])} … {(r.stderr or r.stdout)[-800:]}")
    if not quiet and r.returncode != 0:
        log("명령 실패(계속):", " ".join(args[:6]), (r.stderr or "")[-300:])
    return r


def dc(env, *args, check=True, timeout=900):
    return sh(COMPOSE + list(args), env=env, check=check, timeout=timeout)


def http_json(method, url, body=None, token=None, timeout=15):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else None
        except ValueError:
            return e.code, None
    except (urllib.error.URLError, OSError, ValueError):
        return 0, None


def gate_status():
    status, data = http_json("GET", f"{GATE_URL}/status", timeout=5)
    return data if status == 200 else None


def gate_stage(name, allowance):
    status, data = http_json("POST", f"{GATE_URL}/stage", {"name": name, "allowance": allowance}, timeout=5)
    if status != 200:
        raise RuntimeError(f"관문 단계 설정 실패({status})")
    return data


def app_cid(env):
    # 멈춘 컨테이너도(-a) — 앱이 죽은 뒤에도 OOMKilled·종료 코드를 읽기 위해.
    return dc(env, "ps", "-a", "-q", "app", check=False).stdout.strip()


def app_state(env):
    cid = app_cid(env)
    if not cid:
        return {"Running": False, "missing": True}
    r = sh(["docker", "inspect", "-f", "{{json .State}}", cid], check=False, quiet=True)
    try:
        s = json.loads(r.stdout)
    except ValueError:
        return {"Running": False, "inspect_error": True}
    return {k: s.get(k) for k in ("Status", "Running", "OOMKilled", "ExitCode", "StartedAt", "FinishedAt")}


def psql(env, sql, timeout=60):
    r = dc(env, "exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-AtF", "\t", "-c", sql, check=False, timeout=timeout)
    return [line.split("\t") for line in r.stdout.splitlines() if line.strip()] if r.returncode == 0 else None


def prom(query, at):
    url = f"{PROM_URL}/api/v1/query?" + urllib.parse.urlencode({"query": query, "time": f"{at:.3f}"})
    status, data = http_json("GET", url, timeout=20)
    if status != 200 or not data:
        return None
    return [{"metric": r.get("metric", {}), "value": r.get("value", [None, None])[1]} for r in data.get("data", {}).get("result", [])]


# ---------------------------------------------------------------- 준비물(인증서·토큰·비밀값)

def make_cert(cert_dir: Path):
    cnf = cert_dir / "san.cnf"
    cnf.write_text("\n".join([
        "[req]", "distinguished_name=dn", "x509_extensions=v3", "prompt=no", "[dn]", "CN=t83-egress-gate", "[v3]",
        "subjectAltName=" + ",".join(f"DNS:{h}" for h in GATE_SANS), "basicConstraints=critical,CA:FALSE",
        "keyUsage=critical,digitalSignature,keyEncipherment", "extendedKeyUsage=serverAuth",
        "subjectKeyIdentifier=hash", "authorityKeyIdentifier=keyid:always", ""]), encoding="utf-8")
    sh(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-keyout", str(cert_dir / "gate.key"),
        "-out", str(cert_dir / "gate.pem"), "-config", str(cnf)])
    os.chmod(cert_dir / "gate.key", 0o644)  # 관문 컨테이너가 읽는다. 복제 전용·이틀짜리·끝나면 임시 폴더와 함께 지움


def make_tokens(private_dir: Path):
    spec = importlib.util.spec_from_file_location("make_tokens", REPO / "docs/memory-diet/00-baseline/reproduce/make_tokens.py")
    mt = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mt)
    now = int(time.time())
    path = private_dir / "tokens.json"
    path.write_text(json.dumps([mt.token(n, now) for n in range(1, 301)]), encoding="utf-8")
    return json.loads(path.read_text(encoding="utf-8"))


def read_urls():
    return [line.strip() for line in (HERE / "urls.txt").read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.startswith("#")]


# ---------------------------------------------------------------- 표본

class Sampler(threading.Thread):
    """5초마다 앱 컨테이너 cgroup(메모리·PSI·CPU)·VM /proc(참고)과 docker top 프로세스를 남긴다."""

    def __init__(self, env, out: Path):
        super().__init__(daemon=True)
        self.env, self.out, self.stop_flag, self.stage = env, out, threading.Event(), "boot"

    def read_cgroup(self, cid):
        script = "for f in " + " ".join(CGROUP_FILES) + "; do echo \"@@ $f\"; cat \"$f\" 2>/dev/null; done"
        r = sh(["docker", "exec", cid, "sh", "-c", script], check=False, quiet=True, timeout=20)
        if r.returncode != 0:
            return None
        files, cur = {}, None
        for line in r.stdout.splitlines():
            if line.startswith("@@ "):
                cur = line[3:].strip()
                files[cur] = []
            elif cur:
                files[cur].append(line)
        return parse_cgroup(files)

    def read_procs(self, cid):
        r = sh(["docker", "top", cid, "-eo", "pid,rss,comm"], check=False, quiet=True, timeout=20)
        if r.returncode != 0:
            return None
        groups = {}
        for line in r.stdout.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 3 and parts[1].isdigit():
                comm = parts[2]
                key = "java" if comm == "java" else "python" if comm.startswith("python") else \
                    "ffmpeg" if comm.startswith("ff") else "yt-dlp" if "yt-dlp" in comm else "other"
                g = groups.setdefault(key, {"count": 0, "rss_kb_sum": 0, "rss_kb_max": 0})
                g["count"] += 1
                g["rss_kb_sum"] += int(parts[1])
                g["rss_kb_max"] = max(g["rss_kb_max"], int(parts[1]))
        return groups

    def run(self):
        with (self.out / "cgroup.jsonl").open("a", encoding="utf-8") as cg, (self.out / "procs.jsonl").open("a", encoding="utf-8") as pr:
            while not self.stop_flag.is_set():
                cid = app_cid(self.env)
                if cid:
                    t = time.time()
                    c = self.read_cgroup(cid)
                    if c:
                        cg.write(json.dumps(dict(c, t=t, stage=self.stage)) + "\n")
                        cg.flush()
                    p = self.read_procs(cid)
                    if p is not None:
                        pr.write(json.dumps({"t": t, "stage": self.stage, "procs": p}) + "\n")
                        pr.flush()
                self.stop_flag.wait(5)


def _kv(lines):
    out = {}
    for line in lines:
        parts = line.split()
        if len(parts) >= 2:
            try:
                out[parts[0].rstrip(":")] = int(parts[1])
            except ValueError:
                pass
    return out


def _psi(lines):
    out = {}
    for line in lines:
        parts = line.split()
        if not parts:
            continue
        kind = parts[0]
        for item in parts[1:]:
            if "=" in item:
                k, v = item.split("=", 1)
                try:
                    out[f"{kind}_{k}"] = float(v)
                except ValueError:
                    pass
    return out


def parse_cgroup(files: dict) -> dict:
    def one(name):
        v = (files.get(name) or [""])[0].strip()
        return None if not v else (None if v == "max" else int(v)) if v.isdigit() or v == "max" else None

    stat = _kv(files.get("/sys/fs/cgroup/memory.stat", []))
    meminfo = _kv(files.get("/proc/meminfo", []))
    current, limit = one("/sys/fs/cgroup/memory.current"), one("/sys/fs/cgroup/memory.max")
    avail = None
    if current is not None and limit is not None:
        # 컨테이너 안 "남은 메모리": 상한 − 사용 + 다시 쓸 수 있는 파일 캐시(inactive_file). 운영 MemAvailable과 같은 뜻으로 쓰려는 근사값.
        avail = limit - current + stat.get("inactive_file", 0)
    return {
        "mem_current": current, "mem_max": limit, "mem_peak": one("/sys/fs/cgroup/memory.peak"),
        "mem_anon": stat.get("anon"), "mem_file": stat.get("file"), "mem_inactive_file": stat.get("inactive_file"),
        "mem_kernel": stat.get("kernel"), "mem_sock": stat.get("sock"), "cgroup_avail": avail,
        "events": _kv(files.get("/sys/fs/cgroup/memory.events", [])),
        "psi_mem": _psi(files.get("/sys/fs/cgroup/memory.pressure", [])),
        "psi_cpu": _psi(files.get("/sys/fs/cgroup/cpu.pressure", [])),
        "cpu": _kv(files.get("/sys/fs/cgroup/cpu.stat", [])),
        "vm_mem_available_kb": meminfo.get("MemAvailable"), "vm_mem_total_kb": meminfo.get("MemTotal"),
        "vm_psi_mem": _psi(files.get("/proc/pressure/memory", [])),
    }


# ---------------------------------------------------------------- 감시(Google·Gemini 우회·시간)

class Watchdog(threading.Thread):
    def __init__(self, ctx):
        super().__init__(daemon=True)
        self.ctx, self.stop_flag = ctx, threading.Event()

    def run(self):
        last_db = 0.0
        with (self.ctx["out"] / "gate.jsonl").open("a", encoding="utf-8") as f:
            while not self.stop_flag.is_set():
                s = gate_status()
                if s is None:
                    self.ctx["gate_misses"] = self.ctx.get("gate_misses", 0) + 1
                    if self.ctx["gate_misses"] >= 5:
                        emergency_stop(self.ctx, "관문 상태를 15초 넘게 못 읽음")
                else:
                    self.ctx["gate_misses"] = 0
                    f.write(json.dumps({"t": time.time(), "total": s["total"], "stage": s["stage"]["name"],
                                        "stage_forwarded": s["stage"]["gemini_forwarded"], "stopped": s["stopped"]}) + "\n")
                    f.flush()
                    if s["total"]["google_attempts"] > self.ctx["gate_base"]["google_attempts"]:
                        emergency_stop(self.ctx, "Google 호출 시도가 관문에 도착")
                    elif s["stopped"]:
                        emergency_stop(self.ctx, f"관문 정지: {s['stopped']}")
                if self.ctx["uses_gemini"] and self.ctx.get("in_stage") and safety.past_window_end(time.time()):
                    emergency_stop(self.ctx, "한국 시간 07:00이 지남")
                if time.time() - last_db >= 15 and s is not None:
                    last_db = time.time()
                    rows = psql(self.ctx["env"], "SELECT provider, success, count(*) FROM api_call_logs GROUP BY 1,2", timeout=20)
                    if rows is not None:
                        gem = sum(int(c) for p, _, c in rows if p == "gemini")
                        google_ok = sum(int(c) for p, ok, c in rows if p.startswith("google") and ok == "t")
                        seen = (s["total"]["gemini_forwarded"] - self.ctx["gate_base"]["gemini_forwarded"]
                                + s["total"]["gemini_blocked"] - self.ctx["gate_base"]["gemini_blocked"])
                        if google_ok > 0:
                            emergency_stop(self.ctx, f"복제 DB에 성공한 Google 호출 기록 {google_ok}건")
                        elif safety.bypass_suspected(gem, seen):
                            emergency_stop(self.ctx, f"관문 우회 의심: DB gemini {gem}줄 > 관문 {seen}건")
                self.stop_flag.wait(3)


def emergency_stop(ctx, reason):
    with ctx["lock"]:
        if ctx.get("stopped"):
            return
        ctx["stopped"] = reason
    log("긴급 멈춤:", reason)
    http_json("POST", f"{GATE_URL}/stop", {"reason": reason}, timeout=5)
    k6_stop()
    cid = app_cid(ctx["env"])
    if cid:
        sh(["docker", "kill", cid], check=False, quiet=True, timeout=60)


# ---------------------------------------------------------------- k6

def k6_start(env, label, extra, limit_s):
    args = COMPOSE + ["--profile", "load", "run", "--rm", "--service-ports", "-e", f"LABEL={label}"]
    for k, v in extra.items():
        args += ["-e", f"{k}={v}"]
    args += ["k6", "run", "--quiet", "--address", "0.0.0.0:6565", "/scripts/t83.js"]
    p = subprocess.Popen(args, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    p.limit = limit_s
    return p


def k6_stop():
    body = {"data": {"type": "status", "id": "default", "attributes": {"stopped": True}}}
    return http_json("PATCH", f"{K6_URL}/v1/status", body, timeout=5)[0]


def k6_wait(p):
    try:
        return p.communicate(timeout=p.limit)[0] or ""
    except subprocess.TimeoutExpired:
        p.kill()
        return (p.communicate()[0] or "") + f"\n[run_t83] k6가 {p.limit}초 안에 끝나지 않아 멈춤"


def k6_values(path: Path):
    if not path.exists():
        return {"missing": True}
    m = json.loads(path.read_text(encoding="utf-8")).get("metrics", {})
    out = {}
    for kind in ("browse", "photo"):
        row = {c: int(m.get(f"n_{kind}_{c}", {}).get("values", {}).get("count", 0))
               for c in ("ok", "c503", "c5xx", "timeout", "other", "retry_after")}
        lat = m.get(f"lat_{kind}", {}).get("values", {})
        row["p95_ms"] = round(lat.get("p(95)", 0) or 0)
        row["max_ms"] = round(lat.get("max", 0) or 0)
        total = sum(row[c] for c in ("ok", "c503", "c5xx", "timeout", "other"))
        row["total"] = total
        row["no_response_ratio"] = round(row["timeout"] / total, 4) if total else 0.0
        out[kind] = row
    # 사진 준비 시간(t83.js): 첫 요청부터 Retry-After를 따라 다시 물어 처음 2xx를 받을 때까지. 상한 안에 못 받으면 not_ready.
    # 첫 응답 성공(first_ok)은 ABBA 1차의 "사진 성공"과 같은 뜻(요청 한 번에 사진을 받음).
    ready = m.get("lat_photo_ready", {}).get("values", {})
    out["photo_ready"] = {
        "first_ok": int(m.get("n_photo_first_ok", {}).get("values", {}).get("count", 0)),
        "ready": int(m.get("n_photo_ready", {}).get("values", {}).get("count", 0)),
        "not_ready": int(m.get("n_photo_not_ready", {}).get("values", {}).get("count", 0)),
        "med_s": round((ready.get("med", 0) or 0) / 1000, 1),
        "max_s": round((ready.get("max", 0) or 0) / 1000, 1),
    }
    return out


# ---------------------------------------------------------------- 회차

def boot(ctx, jar_label):
    env = ctx["env"]
    env["APP_JAR"] = jar_label
    # 회차(JAR 이름)별 앱 환경 값(계획의 app_env_by_jar). 같은 JAR로 전/후를 나눌 때 쓴다 — 예: before는 남은 메모리 기준을 끈다.
    # 다른 이름에만 있는 키는 지워 앞 회차 값이 남지 않게 한다.
    by_jar = ctx.get("app_env_by_jar") or {}
    for key in {k for values in by_jar.values() for k in values}:
        if key in by_jar.get(jar_label, {}):
            env[key] = str(by_jar[jar_label][key])
        else:
            env.pop(key, None)
    env["APP_CPUS"] = "1"  # 기동·예열만 1 CPU(앞 단계와 같음), 측정은 0.125
    log(f"회차 {ctx['rep']}({jar_label}): 깨끗이 내리고 올림")
    dc(env, "--profile", "load", "down", "-v", "--remove-orphans", check=False)
    dc(env, "up", "-d", "db", "toxiproxy", "kafka", "gate", "prometheus", timeout=600)
    for _ in range(60):
        if gate_status():
            break
        time.sleep(2)
    else:
        raise RuntimeError("관문이 뜨지 않음")
    ctx["gate_base"] = gate_status()["total"]
    gate_stage(f"{ctx['run_label']}/boot", 0)
    dc(env, "exec", "-T", "toxiproxy", "/toxiproxy-cli", "toxic", "add", "-t", "latency", "-a", f"latency={DB_LATENCY_MS}",
       "-n", "lat", "pg")
    ctx["meta"]["toxiproxy"] = dc(env, "exec", "-T", "toxiproxy", "/toxiproxy-cli", "inspect", "pg", check=False).stdout.strip()[-400:]
    dc(env, "up", "-d", "app", timeout=600)
    for i in range(200):
        status, data = http_json("GET", f"{APP_URL}/actuator/health", timeout=5)
        if status == 200 and data and data.get("status") == "UP":
            log(f"앱 UP({i * 3}초)")
            break
        if not app_state(env).get("Running"):
            raise RuntimeError(f"앱이 기동 중 멈춤: {app_state(env)}")
        time.sleep(3)
    else:
        raise RuntimeError("앱이 10분 안에 UP이 되지 않음")
    seed = dc(env, "exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-f", "/seed/seed_t83.sql", timeout=300)
    ctx["meta"]["seed"] = seed.stdout.strip().splitlines()[-5:]
    ctx["meta"]["versions"] = {
        "yt_dlp": dc(env, "exec", "-T", "app", "yt-dlp", "--version", check=False).stdout.strip(),
        "python": dc(env, "exec", "-T", "app", "python3", "--version", check=False).stdout.strip(),
        "ffmpeg": (dc(env, "exec", "-T", "app", "ffmpeg", "-version", check=False).stdout.splitlines() or [""])[0][:80],
    }
    log("예열: 조회 5명 60초(1 CPU)")
    p = k6_start(env, f"{ctx['run_label']}-warmup", {"USERS": 5, "DURATION": "60s", "PHOTOS": 0}, 240)
    (ctx["out"] / f"k6-{ctx['run_label']}-warmup.log").write_text(k6_wait(p), encoding="utf-8")
    sh(["docker", "update", "--cpus", "0.125", app_cid(env)])
    env["APP_CPUS"] = "0.125"
    log("0.125 CPU로 내림, 쉬는 상태 60초")
    ctx["sampler"].stage = f"{ctx['run_label']}/idle"
    time.sleep(60)


def recover_job_id(env, user, tries=6, wait_s=5):
    """접수 응답을 못 받았을 때 그 사용자의 가장 최근 분석 작업 id를 DB에서 찾는다(분석 사용자 201~는 회차마다 한 번만 접수).
    서버가 아직 저장 중일 수 있어 잠깐씩 몇 번 다시 본다. 못 찾으면 None."""
    for _ in range(tries):
        rows = psql(env, f"SELECT id FROM processing_jobs WHERE user_id = {int(user)} ORDER BY id DESC LIMIT 1") or []
        if rows and rows[0] and rows[0][0]:
            return int(rows[0][0])
        time.sleep(wait_s)
    return None


def run_stage(ctx, plan, st):
    env, out, label = ctx["env"], ctx["out"], f"{ctx['run_label']}-{st['name']}"
    allowance = safety.stage_allowance(plan, st)
    uses_external = plan.get("uses_gemini") or st.get("analyses", 0) or st.get("photos", 0)
    row = {"run": ctx["run_label"], "jar": ctx["jar"], "rep": ctx["rep"], "stage": st["name"], "users": st["users"],
           "analyses": st.get("analyses", 0), "photos": st.get("photos", 0), "gemini_allowance": allowance}
    if plan.get("uses_gemini"):
        ok, msg = safety.kst_window_ok(time.time(), st["max_s"] + 180)
        row["window"] = msg
        if not ok:
            row["skipped"] = msg
            return row
    s = gate_status()
    if s is None:
        row["skipped"] = "관문 상태를 읽지 못함"
        return row
    ok, msg = safety.budget_check(s["remaining_global"], allowance)
    row["budget"] = msg
    if not ok:
        row["skipped"] = msg
        return row
    if ctx.get("stopped"):
        row["skipped"] = f"앞서 멈춤: {ctx['stopped']}"
        return row
    g0 = gate_stage(f"{label}", allowance)["total"]
    db0 = psql(env, "SELECT coalesce(max(id),0) FROM api_call_logs")
    api_base = int(db0[0][0]) if db0 else 0
    ctx["sampler"].stage = label
    ctx["in_stage"] = bool(uses_external)
    log(f"단계 {label}: 사용자 {st['users']}, 분석 {row['analyses']}, 사진 {row['photos']}, Gemini 몫 {allowance}")
    t0 = time.time()
    p = k6_start(env, label, {"USERS": st["users"], "DURATION": f"{st['max_s']}s", "PHOTOS": row["photos"],
                              "PHOTO_FIRST": ctx["photo_ptr"], "PHOTO_START": f"{st.get('photo_start_s', 20)}s",
                              "PHOTO_READY_CAP_S": st.get("photo_ready_cap_s", 120)}, st["max_s"] + 240)
    ctx["photo_ptr"] += row["photos"]
    time.sleep(st.get("analysis_start_s", 10))
    jobs = []
    for _ in range(row["analyses"]):
        if ctx.get("stopped"):
            break
        url = ctx["urls"][ctx["url_ptr"] % len(ctx["urls"])]
        user = 201 + ctx["url_ptr"]
        ctx["url_ptr"] += 1
        # 회차마다 JVM을 새로 띄워 첫 접수는 0.125 CPU에서 18~30초 걸렸고(ABBA 1차 r1 19초·r2 22초·r3 29초), r4는 30초를 넘어
        # 응답을 못 받았다(status 0). 서버는 그 분석을 끝까지 했는데(앱 로그 ProcessingJob 1 DONE) 실행기가 jobId를 잃어
        # "분석 미완료"로 셌다. 그래서 기다림을 늘리고, 그래도 못 받으면 그 사용자의 작업을 DB에서 찾는다.
        status, data = http_json("POST", f"{APP_URL}/api/shares", {"url": url}, token=ctx["tokens"][user - 1],
                                 timeout=SHARE_POST_TIMEOUT_S)
        job_id = (data or {}).get("jobId")
        recovered = False
        if not job_id:
            job_id = recover_job_id(env, user)
            recovered = job_id is not None
        jobs.append({"user": user, "url": url, "status": status, "jobId": job_id, "jobIdFromDb": recovered,
                     "alreadyAnalyzed": (data or {}).get("alreadyAnalyzed"), "submitted": time.time()})
    ids = [j["jobId"] for j in jobs if j["jobId"]]
    done_rows = {}
    while True:
        now = time.time()
        if ctx.get("stopped") or not app_state(env).get("Running"):
            break
        if ids:
            rows = psql(env, "SELECT id, status, coalesce(analysis_status,''), extract(epoch from created_at at time zone 'Asia/Seoul'),"
                             " extract(epoch from coalesce(analysis_finished_at, updated_at) at time zone 'Asia/Seoul'),"
                             " left(coalesce(error_message,''),160) FROM processing_jobs WHERE id IN ("
                             + ",".join(str(int(i)) for i in ids) + ")") or []
            done_rows = {int(r[0]): r for r in rows}
        finished = all(int(i) in done_rows and done_rows[int(i)][1] in ("DONE", "FAILED") for i in ids)
        if now - t0 >= st["max_s"] or (finished and now - t0 >= st["min_s"]):
            break
        time.sleep(5)
    k6_stop()
    (out / f"k6-{label}.log").write_text(k6_wait(p), encoding="utf-8")
    t1 = time.time()
    ctx["in_stage"] = False
    g1 = gate_stage(f"{label}/cooldown", 0)
    stage_gate = next((h for h in reversed(_ledger_history()) if h.get("name") == label), None)
    api = psql(env, f"SELECT provider, success, count(*) FROM api_call_logs WHERE id > {api_base} GROUP BY 1,2") or []
    for j in jobs:
        r = done_rows.get(int(j["jobId"])) if j["jobId"] else None
        if r:
            j.update({"job_status": r[1], "analysis_status": r[2], "error": r[5] or None})
            try:
                j["done_s"] = round(float(r[4]) - float(r[3]), 1) if r[1] in ("DONE", "FAILED") else None
            except ValueError:
                j["done_s"] = None
    done_s = [j["done_s"] for j in jobs if j.get("done_s") is not None and j.get("job_status") == "DONE"]
    row.update({
        "t0": t0, "t1": t1, "seconds": round(t1 - t0), "k6": k6_values(out / f"k6-{label}.json"), "jobs": jobs,
        "analysis_done": sum(1 for j in jobs if j.get("job_status") == "DONE"),
        "analysis_failed": sum(1 for j in jobs if j.get("job_status") == "FAILED"),
        "analysis_unfinished": sum(1 for j in jobs if j.get("job_status") not in ("DONE", "FAILED")),
        "analysis_done_s": {"min": min(done_s), "median": statistics.median(done_s), "max": max(done_s)} if done_s else None,
        "gate": {
            "gemini_forwarded": g1["total"]["gemini_forwarded"] - g0["gemini_forwarded"],
            "gemini_blocked": g1["total"]["gemini_blocked"] - g0["gemini_blocked"],
            "kakao_forwarded": g1["total"]["kakao_forwarded"] - g0["kakao_forwarded"],
            "google_attempts": g1["total"]["google_attempts"] - g0["google_attempts"],
            "by_caller": (stage_gate or {}).get("gemini_by_caller"),
            "experiment_total_after": g1["total"]["gemini_forwarded"],
        },
        "api_call_logs": [{"provider": a, "success": b == "t", "count": int(c)} for a, b, c in api],
        "app_state": app_state(env),
        "samples": stage_samples(out, label),
        "prom": prom_stage(t0, t1),
        "stopped": ctx.get("stopped"),
    })
    row["verdict"] = verdict(plan, row)
    log(f"  끝 {row['seconds']}초: 분석 완료 {row['analysis_done']}/{row['analyses']}, Gemini 보냄 {row['gate']['gemini_forwarded']}"
        f"(거절 {row['gate']['gemini_blocked']}), 카카오 {row['gate']['kakao_forwarded']}, Google {row['gate']['google_attempts']},"
        f" 판정 {row['verdict']}")
    return row


def _ledger_history():
    try:
        return json.loads((STATE_DIR / "ledger.json").read_text(encoding="utf-8")).get("stages", [])
    except (OSError, ValueError):
        return []


def stage_samples(out: Path, label: str):
    rows = []
    path = out / "cgroup.jsonl"
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                r = json.loads(line)
            except ValueError:
                continue
            if r.get("stage") == label:
                rows.append(r)
    procs = []
    ppath = out / "procs.jsonl"
    if ppath.exists():
        for line in ppath.read_text(encoding="utf-8").splitlines():
            try:
                r = json.loads(line)
            except ValueError:
                continue
            if r.get("stage") == label:
                procs.append(r["procs"])
    if not rows:
        return {"count": 0}
    mib = lambda v: None if v is None else round(v / 1048576, 1)  # noqa: E731
    first, last = rows[0], rows[-1]
    secs = max(1e-9, last["t"] - first["t"])
    cpu_us = (last["cpu"].get("usage_usec", 0) - first["cpu"].get("usage_usec", 0))
    thr_us = (last["cpu"].get("throttled_usec", 0) - first["cpu"].get("throttled_usec", 0))
    peak_vals = [r["mem_peak"] for r in rows if r.get("mem_peak")]
    return {
        "count": len(rows),
        "mem_current_max_mib": mib(max((r["mem_current"] or 0) for r in rows)),
        "mem_peak_mib": mib(max(peak_vals)) if peak_vals else None,  # 회차 시작부터의 최고(커널 memory.peak)
        "mem_max_mib": mib(rows[-1].get("mem_max")),
        "cgroup_avail_min_mib": mib(min((r["cgroup_avail"] for r in rows if r.get("cgroup_avail") is not None), default=None)),
        "vm_mem_available_min_mib": (round(min(r["vm_mem_available_kb"] for r in rows if r.get("vm_mem_available_kb")) / 1024, 1)
                                     if any(r.get("vm_mem_available_kb") for r in rows) else None),
        "psi_mem_some_avg10_max": max((r["psi_mem"].get("some_avg10", 0) for r in rows), default=None),
        "psi_mem_full_avg10_max": max((r["psi_mem"].get("full_avg10", 0) for r in rows), default=None),
        "psi_mem_some_stall_ms": round((last["psi_mem"].get("some_total", 0) - first["psi_mem"].get("some_total", 0)) / 1000),
        "psi_mem_full_stall_ms": round((last["psi_mem"].get("full_total", 0) - first["psi_mem"].get("full_total", 0)) / 1000),
        "psi_cpu_some_avg10_max": max((r["psi_cpu"].get("some_avg10", 0) for r in rows), default=None),
        "vm_psi_mem_some_avg10_max": max((r["vm_psi_mem"].get("some_avg10", 0) for r in rows), default=None),
        "cpu_cores_avg": round(cpu_us / 1e6 / secs, 3),
        "cpu_throttled_pct": round(100 * thr_us / 1e6 / secs, 1),
        "oom_kill": last["events"].get("oom_kill", 0) - first["events"].get("oom_kill", 0),
        "mem_events_max": last["events"].get("max", 0) - first["events"].get("max", 0),
        "java_rss_max_mib": round(max((p.get("java", {}).get("rss_kb_max", 0) for p in procs), default=0) / 1024, 1),
        "python_count_max": max((p.get("python", {}).get("count", 0) for p in procs), default=0),
        "python_rss_sum_max_mib": round(max((p.get("python", {}).get("rss_kb_sum", 0) for p in procs), default=0) / 1024, 1),
        "ffmpeg_count_max": max((p.get("ffmpeg", {}).get("count", 0) for p in procs), default=0),
    }


def prom_stage(t0, t1):
    w = f"{max(15, int(t1 - t0))}s"
    q = {
        "status_count": f"sum by (status)(increase(http_server_requests_seconds_count{{uri!~'/actuator.*'}}[{w}])) > 0",
        "admission_rejected": f"sum by (reason)(increase(trova_admission_rejected_total[{w}]))",
        "admission_waiting_max": f"max(max_over_time(trova_admission_waiting[{w}]))",
        "hikari_pending_max": f"max(max_over_time(hikaricp_connections_pending[{w}]))",
        "heavy_rejected": f"sum without (instance, job)(increase(trova_heavy_rejected_total[{w}]))",
        "heavy_active_max": f"max without (instance, job)(max_over_time(trova_heavy_active[{w}]))",
        # 기본 자리가 찼을 때 남은 메모리 판단 결과(allow·low_memory·memory_pressure·cpu_pressure·unreadable·hard_max).
        # ABBA 1차는 사진 2개 = 기본 자리 2개라 이 값이 0이었다(변경이 한 번도 안 쓰임) — README "ABBA 1차 결과와 원인".
        "heavy_extra": f"sum by (outcome)(increase(trova_heavy_extra_total[{w}]))",
    }
    return {k: prom(v, t1) for k, v in q.items()}


def verdict(plan, row):
    rule = plan.get("fail_rule", {})
    reasons = []
    if row.get("stopped"):
        reasons.append("긴급 멈춤")
    s = row.get("samples", {})
    if (s.get("oom_kill") or 0) > 0 or row.get("app_state", {}).get("OOMKilled") or not row.get("app_state", {}).get("Running"):
        reasons.append("OOM·앱 종료")
    k = row.get("k6", {})
    if rule.get("any_5xx", True) and any((k.get(x, {}).get("c5xx") or 0) > 0 for x in ("browse", "photo")):
        reasons.append("5xx")
    limit = rule.get("no_response_ratio", 0.2)
    if (k.get("browse", {}).get("no_response_ratio") or 0) > limit:
        reasons.append(f"응답 없음 {limit:.0%} 초과")
    if row.get("analysis_unfinished"):
        reasons.append("분석 미완료")
    return "실패: " + ", ".join(reasons) if reasons else "통과"


def run_rep(ctx, plan, jar_label):
    ctx.update({"jar": jar_label, "photo_ptr": 1, "url_ptr": 0, "stopped": None, "in_stage": False})
    rows = []
    sampler = Sampler(ctx["env"], ctx["out"])
    ctx["sampler"] = sampler
    sampler.start()
    watchdog = Watchdog(ctx)
    try:
        boot(ctx, jar_label)
        watchdog.start()
        for st in plan["stages"]:
            row = run_stage(ctx, plan, st)
            rows.append(row)
            if row.get("skipped"):
                log(f"단계 {st['name']} 건너뜀: {row['skipped']}")
                break
            if ctx.get("stopped") or (plan.get("stop_after_failed_stage", True) and row["verdict"] != "통과"):
                break
            sampler.stage = f"{ctx['run_label']}-{st['name']}/cooldown"
            time.sleep(plan.get("cooldown_s", 60))
    except Exception as e:  # 실패도 기록하고 내린다
        ctx["meta"].setdefault("errors", []).append(f"{ctx['run_label']}: {type(e).__name__}: {e}")
        log("오류:", type(e).__name__, e)
    finally:
        watchdog.stop_flag.set()
        sampler.stop_flag.set()
        try:
            if gate_status():
                gate_stage(f"{ctx['run_label']}/end", 0)
        except RuntimeError:
            pass
        cid = app_cid(ctx["env"])
        if cid:
            logs = sh(["docker", "logs", "--tail", "4000", cid], check=False, quiet=True, timeout=120)
            (ctx["out"] / f"app-{ctx['run_label']}.log").write_text((logs.stdout or "") + (logs.stderr or ""), encoding="utf-8")
        for gc in ctx["out"].glob("gc.log*"):
            gc.rename(ctx["out"] / f"{ctx['run_label']}-{gc.name}")
        dc(ctx["env"], "--profile", "load", "down", "-v", "--remove-orphans", check=False)
    return rows


# ---------------------------------------------------------------- 요약

def _labelled(rows, label):
    """Prometheus 결과 [{metric: {label: v}, value: "3"}] → "v 3, …"(0인 것은 뺀다). 결과가 없으면 —."""
    if not rows:
        return "—"
    parts = []
    for r in rows:
        try:
            n = round(float(r.get("value") or 0))
        except (TypeError, ValueError):
            continue
        if n > 0:
            parts.append(f"{(r.get('metric') or {}).get(label, '?')} {n}")
    return ", ".join(parts) if parts else "0"


def write_summary(out: Path):
    res = json.loads((out / "results.json").read_text(encoding="utf-8"))
    lines = [f"# T83 결과 — {res['meta'].get('plan')} ({res['meta'].get('mode')})", "",
             f"- 시작 {res['meta'].get('started_kst')}, 회차 순서 {res['meta'].get('order')}, DB 지연 {res['meta'].get('db_latency_ms')}ms",
             f"- 관문 누적(실험 전체) 시작 {res['meta'].get('gate_total_start')} → 끝 {res['meta'].get('gate_total_end')}",
             f"- 멈춤·오류: {res['meta'].get('stops') or '없음'} / {res['meta'].get('errors') or '없음'}",
             f"- 한국 시간 창(01~07시): {'시간 창 예외: ' + res['meta']['window_override'] if res['meta'].get('window_override') else '적용'}", "",
             "| 회차 | 단계 | 사용자 | 분석 완료/접수 | 분석 끝(중앙·최대 초) | 조회 성공/503/5xx/응답없음 | 사진 성공/503/응답없음 | 사진 첫 응답 성공·준비/못 받음·준비 중앙·최대 초 | 사진 거절 이유 | 더 준 자리 판단 | 컨테이너 최대 MiB | 남은(cgroup) 최저 MiB | VM MemAvailable 최저 MiB | PSI mem some/full avg10 최대 | PSI cpu some avg10 최대 | CPU 코어·제한% | OOM | Gemini 보냄/거절 | 카카오 | Google | 판정 |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in res["rows"]:
        if r.get("skipped"):
            lines.append(f"| {r['run']} | {r['stage']} | {r['users']} |" + " — |" * 17 + f" 건너뜀: {r['skipped']} |")
            continue
        b, ph, s, g = r["k6"].get("browse", {}), r["k6"].get("photo", {}), r["samples"], r["gate"]
        pr = r["k6"].get("photo_ready") or {}
        ds = r.get("analysis_done_s") or {}
        pm = r.get("prom") or {}
        lines.append(
            f"| {r['run']} | {r['stage']} | {r['users']} | {r['analysis_done']}/{r['analyses']} | {ds.get('median', '—')}·{ds.get('max', '—')} |"
            f" {b.get('ok')}/{b.get('c503')}/{b.get('c5xx')}/{b.get('timeout')} | {ph.get('ok')}/{ph.get('c503')}/{ph.get('timeout')} |"
            f" {pr.get('first_ok', '—')}·{pr.get('ready', '—')}/{pr.get('not_ready', '—')}·{pr.get('med_s', '—')}·{pr.get('max_s', '—')} |"
            f" {_labelled(pm.get('heavy_rejected'), 'reason')} | {_labelled(pm.get('heavy_extra'), 'outcome')} |"
            f" {s.get('mem_current_max_mib')} | {s.get('cgroup_avail_min_mib')} | {s.get('vm_mem_available_min_mib')} |"
            f" {s.get('psi_mem_some_avg10_max')}/{s.get('psi_mem_full_avg10_max')} | {s.get('psi_cpu_some_avg10_max')} |"
            f" {s.get('cpu_cores_avg')}·{s.get('cpu_throttled_pct')} |"
            f" {s.get('oom_kill')} | {g['gemini_forwarded']}/{g['gemini_blocked']} | {g['kakao_forwarded']} | {g['google_attempts']} | {r['verdict']} |")
    lines += ["", "- VM MemAvailable·VM PSI는 Docker VM 전체 값이라 운영 서버 값과 뜻이 다르다(참고용). 비교는 cgroup 값으로 한다.",
              "- Gemini 보냄은 관문이 실제 서버로 보낸 HTTP 요청 수(재시도 포함). 카카오도 같은 방식.",
              "- 사진 준비: 첫 요청부터 Retry-After를 따라 다시 물어 처음 2xx를 받기까지(상한 PHOTO_READY_CAP_S). 사진 성공/503은 그 모든 응답의 수.",
              "- 더 준 자리 판단: 기본 자리가 찼을 때 남은 메모리 판단 결과 수(allow면 기본 위 자리를 줌). 비어 있으면 기본 자리가 한 번도 안 찼다."]
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------- 모드

def base_env(work: Path, out: Path, secrets_file: Path):
    # 윈도우에서도 compose가 읽게 C:/... 모양(as_posix)으로 넘긴다(앞 단계 run_all.sh의 cygpath -m과 같은 뜻).
    env = dict(os.environ)
    for k in ("CERT_DIR", "PRIVATE_DIR", "JAR_DIR"):
        (work / k.lower()).mkdir(parents=True, exist_ok=True)
    env.update({"CERT_DIR": (work / "cert_dir").as_posix(), "PRIVATE_DIR": (work / "private_dir").as_posix(),
                "JAR_DIR": (work / "jar_dir").as_posix(), "EVIDENCE_DIR": out.as_posix(), "OUT_DIR": out.as_posix(),
                "T83_STATE_DIR": STATE_DIR.as_posix(), "T83_SECRETS_FILE": secrets_file.as_posix(), "APP_JAR": "before",
                "COMPOSE_PROJECT_NAME": PROJECT})
    return env


def preflight():
    log("도커:", sh(["docker", "version", "--format", "{{.Server.Version}} {{.Server.Os}}/{{.Server.Arch}}"], check=False).stdout.strip() or "응답 없음")
    log("이 프로젝트 남은 컨테이너:", sh(["docker", "ps", "-a", "--filter", f"label=com.docker.compose.project={PROJECT}",
                                      "--format", "{{.Names}} {{.State}}"], check=False).stdout.strip() or "없음")
    for name, required in (("본 실험", ("GEMINI_API_KEY", "KAKAO_REST_API_KEY")), ("연기 시험", ("KAKAO_REST_API_KEY",))):
        problems = safety.check_secrets_file(SECRETS, required)
        log(f"비밀값 파일({name}):", "이상 없음" if not problems else "; ".join(problems))
    ledger = STATE_DIR / "ledger.json"
    log("관문 누적:", json.loads(ledger.read_text(encoding="utf-8")) if ledger.exists() else "아직 없음(0)")
    log("한국 시간 창(본 실험 limit 계획 기준):", safety.kst_window_ok(time.time(), 0)[1])
    for plan_name in ("smoke", "limit", "abba"):
        plan = json.loads((HERE / "plans" / f"{plan_name}.json").read_text(encoding="utf-8"))
        log(f"계획 {plan_name}: 단계 {len(plan['stages'])}개, Gemini 몫 합 {safety.plan_allowance(plan)}, 최대 {sum(s['max_s'] for s in plan['stages']) // 60}분")
    log("compose 문법(값을 펼치지 않음):", "이상 없음" if dc(base_env(Path(tempfile.mkdtemp()), HERE, SECRETS if SECRETS.exists() else HERE / "secrets.env.example"),
                                                   "--profile", "load", "config", "--quiet", check=False).returncode == 0 else "오류")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["preflight", "smoke", "run", "report", "down"])
    ap.add_argument("target", nargs="?")
    ap.add_argument("--plan")
    ap.add_argument("--jar", action="append", default=[])
    ap.add_argument("--order")
    ap.add_argument("--out")
    a = ap.parse_args()
    if a.mode == "preflight":
        return preflight()
    if a.mode == "report":
        return write_summary(Path(a.target).resolve())
    if a.mode == "down":
        dc(dict(os.environ, CERT_DIR=".", PRIVATE_DIR=".", JAR_DIR=".", EVIDENCE_DIR=".", OUT_DIR=".", T83_STATE_DIR=str(STATE_DIR),
                T83_SECRETS_FILE=str(HERE / "secrets.env.example")), "--profile", "load", "down", "-v", "--remove-orphans", check=False)
        return log("내림(이 프로젝트만)")

    if a.mode == "smoke":
        plan_path = HERE / "plans" / "smoke.json"
    else:
        if not a.plan:
            sys.exit("--plan이 필요하다(plans/limit.json 또는 plans/abba.json)")
        plan_path = next((p for p in (Path(a.plan), HERE / a.plan, HERE / "plans" / a.plan) if p.is_file()), None)
        if plan_path is None:
            sys.exit(f"계획 파일을 찾지 못함: {a.plan}")
    plan = json.loads(plan_path.read_text(encoding="utf-8"))
    jars = dict(j.split("=", 1) if "=" in j else ("before", j) for j in a.jar)
    if not jars:
        sys.exit("--jar <라벨=JAR 경로>가 필요하다(운영 JAR 또는 운영 커밋으로 빌드한 JAR)")
    order = (a.order or plan.get("order") or " ".join(jars)).split()
    if any(o not in jars for o in order):
        sys.exit(f"순서 {order}에 없는 JAR 라벨이 있다(받은 라벨 {list(jars)})")
    if plan.get("uses_gemini") and a.mode == "smoke":
        sys.exit("연기 시험 계획은 Gemini를 쓰지 않아야 한다")
    if a.mode == "run" and not plan.get("uses_gemini"):
        sys.exit("run은 Gemini를 쓰는 계획만 — 분석 없는 시험은 smoke로")
    try:
        urls = safety.plan_urls(plan, read_urls())
    except ValueError as e:
        sys.exit(f"계획 영상 목록 문제: {e}")
    required = ("KAKAO_REST_API_KEY",) if a.mode == "smoke" else ("GEMINI_API_KEY", "KAKAO_REST_API_KEY")
    problems = safety.check_secrets_file(SECRETS, required)
    if problems:
        sys.exit("비밀값 파일 문제: " + "; ".join(problems))
    if plan.get("uses_gemini"):
        # 시작 조건: 이미지 빌드·기동(약 15분) + 첫 단계 최대 시간이 07:00 전에 끝나야 한다. 단계마다 다시 확인한다.
        # T83_WINDOW_OVERRIDE에 사유가 있으면 시간 창만 통과하고 "시간 창 예외: <사유>"를 남긴다(results.json meta·summary.md에도).
        ok, msg = safety.kst_window_ok(time.time(), 900 + plan["stages"][0]["max_s"])
        if not ok:
            sys.exit(msg)
        log(msg)

    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=False)
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="t83-"))
    secrets_file = SECRETS
    if a.mode == "smoke":
        secrets_file = work / "smoke-secrets.env"
        safety.write_kakao_only(SECRETS, secrets_file)
    env = base_env(work, out, secrets_file)
    if a.mode == "smoke":
        env["GEMINI_GLOBAL_CAP"] = "0"  # 연기 시험: 관문 전체 상한 0(누적과 상관없이 하나도 보내지 않음)
    try:
        make_cert(Path(env["CERT_DIR"]))
        tokens = make_tokens(Path(env["PRIVATE_DIR"]))
        for label, path in jars.items():
            shutil.copyfile(path, Path(env["JAR_DIR"]) / f"{label}.jar")
        meta = {"mode": a.mode, "plan": plan["name"], "order": order, "db_latency_ms": DB_LATENCY_MS,
                "started": time.time(), "started_kst": time.strftime("%Y-%m-%d %H:%M", time.gmtime(time.time() + 9 * 3600)),
                "jars": {k: Path(v).name for k, v in jars.items()}, "app_env": plan.get("app_env", {}),
                "head": sh(["git", "-C", str(REPO), "rev-parse", "HEAD"], check=False).stdout.strip(),
                "window_override": safety.window_override() or None}
        for k, v in plan.get("app_env", {}).items():
            env[k] = str(v)
        log("이미지 빌드")
        dc(env, "build", "app", timeout=1800)
        dc(env, "up", "-d", "gate", timeout=300)
        for _ in range(30):
            if gate_status():
                break
            time.sleep(2)
        meta["gate_total_start"] = (gate_status() or {}).get("total")
        dc(env, "down", "-v", "--remove-orphans", check=False)
        ctx = {"env": env, "out": out, "tokens": tokens, "urls": urls, "meta": meta, "lock": threading.Lock(),
               "uses_gemini": bool(plan.get("uses_gemini")), "app_env_by_jar": plan.get("app_env_by_jar", {})}
        meta["app_env_by_jar"] = ctx["app_env_by_jar"]
        rows = []
        for rep, jar_label in enumerate(order, start=1):
            ctx["rep"] = rep
            ctx["run_label"] = f"r{rep}-{jar_label}"
            rows += run_rep(ctx, plan, jar_label)
            if ctx.get("stopped"):
                meta.setdefault("stops", []).append(f"{ctx['run_label']}: {ctx['stopped']}")
                if "Google" in ctx["stopped"] or "우회" in ctx["stopped"] or "07:00" in ctx["stopped"]:
                    break  # 안전 사유 멈춤은 다음 회차로 넘어가지 않는다
            (out / "results.json").write_text(json.dumps({"meta": meta, "rows": rows}, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
        dc(env, "up", "-d", "gate", check=False, timeout=300)
        time.sleep(3)
        meta["gate_total_end"] = (gate_status() or {}).get("total")
        meta["finished"] = time.time()
        (out / "results.json").write_text(json.dumps({"meta": meta, "rows": rows}, ensure_ascii=False, indent=1, default=str), encoding="utf-8")
        write_summary(out)
        if a.mode == "smoke":
            t0, t1 = meta.get("gate_total_start") or {}, meta.get("gate_total_end") or {}
            d = {k: (t1.get(k, 0) - t0.get(k, 0)) for k in ("gemini_forwarded", "gemini_blocked", "google_attempts", "kakao_forwarded")}
            ok = d["gemini_forwarded"] == 0 and d["google_attempts"] == 0
            log(f"연기 시험 외부 호출: Gemini 보냄 {d['gemini_forwarded']}(관문 거절 {d['gemini_blocked']}), Google {d['google_attempts']},"
                f" 카카오 {d['kakao_forwarded']} → {'통과' if ok else '실패'}")
    finally:
        dc(env, "--profile", "load", "down", "-v", "--remove-orphans", check=False)
        shutil.rmtree(work, ignore_errors=True)
    log(f"끝: {out / 'summary.md'}")


if __name__ == "__main__":
    main()

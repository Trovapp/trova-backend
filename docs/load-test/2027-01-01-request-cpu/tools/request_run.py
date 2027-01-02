"""요청당 앱 CPU 줄이기와 전후 비교(#739) Windows 한 대 실행 도구. 표준 라이브러리와 Docker만.

  python request_run.py build-jars [--set c1,c2,c3]     비교할 JAR을 만들어 build/t739/에 복사하고 sha256을 적는다(재는 동안 다시 빌드되지 않게)
  python request_run.py one --kind m|p|old --variant <이름> --out <레포 밖 폴더> [--smoke]
  python request_run.py plan --block p|m --out-root <레포 밖 폴더> [--from <번호>]      README 5절 차례

새 환경(kind m·p)이 지난 환경(#735 queue_run, #737 cpu_run이 쓴 것)과 다른 것은 셋뿐이다(README 4.1).
- 지표 내보내기: 앱이 60초마다 OTLP로 가짜 수신기(otlp_sink.py)에 보낸다(운영과 같음). 시험 Prometheus는 앱을 긁지 않는다.
- 앱 CPU·RSS·스레드 CPU 기록: 앱 컨테이너 안 `docker exec` 대신 앱 밖 컨테이너(outside_watch.py, 다른 CPU 묶음)가 읽는다.
- 앱 JAR: build/t739/<변형>.jar(sha256 확인).
나머지(운영 JVM 옵션, 앱 CPU 0.35·cpuset 2-3, 대기 100, 처리기 캐시 200·문장 캐시 256, 가짜 외부 API 씨앗 712, DB 지연 31ms, prod10x,
k6 다시 시도 규칙 mix_app_retry.js, k6 CPU 8-15)는 #735·#737과 같다. 지난 도구는 import해서 쓰고 고치지 않는다.
kind old는 지난 환경 그대로(#737 cpu_run의 도구 끔 M 회차 = #735 queue_run q100 M)를 같은 JAR로 돌려 두 환경의 차이를 잰다.
부하 중에는 히스토그램도 힙 덤프도 jcmd도 docker exec도 부르지 않는다. health는 기록만 한다. 시험 서버·가짜 외부 API·시험 DB만 쓴다.
비밀값은 출력하지 않는다.
"""
import argparse
import hashlib
import io
import json
import re
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
LT = HERE.parents[1]
REPO = HERE.parents[3]
QUEUE_TOOLS = LT / "2027-01-01-admission-queue" / "tools"
sys.path.insert(0, str(QUEUE_TOOLS))
import queue_run as qr  # noqa: E402  #735 도구(고치지 않음). import하면 #733 idle_run, #710 heap_run이 따라온다.

ir, hr = qr.ir, qr.hr
OVERRIDE = HERE / "compose.request.yml"
JAR_DIR = REPO / "build" / "t739"
MANIFEST = JAR_DIR / "manifest.json"
WATCH_NAME = "trova-t739-watch"
WATCH_IMAGE = "python:3.12-slim"
PROM = "http://127.0.0.1:19390"
M_STAGES, SURGE2, REST_S = "50:240,100:240,150:240", "150:240", 180
P_STAGES, P_REST_S = "50:240", 60
TRIPS_RATE, TRIPS_SECS = 10, 180
TRIPS_SCRIPT = "/lt/2027-01-01-request-cpu/tools/trips_solo.js"
BASE_SPRING_JSON = ('{"management.metrics.distribution.percentiles-histogram[hikaricp.connections.acquire]":true,'
                    '"management.metrics.distribution.percentiles-histogram[hikaricp.connections.usage]":true}')
# 변형: JAR 이름과 더할 설정. c1p는 base JAR에 Security 관찰을 설정으로만 끈 것(감싸기는 남음, README 3.4).
VARIANTS = {
    "base": ("base", {}),
    "c1": ("c1", {}),
    "c1p": ("base", {"management.observations.enable.spring.security": False}),
    "c2": ("c2", {}),
    "c3": ("c3", {}),
    "set": ("set", {}),
}
# JAR을 만들 소스: main(0367ad9c) 위에 후보 커밋의 src/main 차이만 얹는다. 후보마다 따로 켜고 끌 수 있게 커밋을 나눴다.
BASE_REF = "0367ad9c"
CANDIDATES = {"c1": ("be05737c", "b047e647"), "c3": ("b047e647", "f7b76944"), "c2": ("f7b76944", "65756b84")}
# README 5절 차례(재기 전에 고정). p 묶음 먼저(후보 판정), 그 뒤 m 묶음(판정으로 넣은 후보 모음 set과 base를 번갈아).
PLAN = {
    "p": [("p", v) for v in ["base", "c1", "c1p", "c2", "c3",
                             "c3", "c2", "c1p", "c1", "base",
                             "c1", "base", "c3", "c1p", "c2"]],
    "m": [("old", "base"), ("m", "base"), ("m", "set"), ("m", "set"), ("m", "base"),
          ("m", "base"), ("m", "set"), ("m", "set"), ("m", "base"), ("old", "base")],
    # 덧붙인 측정(README 9절, 5절 차례가 끝난 뒤): 멤버 1~6명 여행만 가진 사용자로 여행 목록 단독, base와 c2 번갈아 3회씩.
    "t": [("t", v) for v in ["base", "c2", "c2", "base", "base", "c2"]],
}
# t 회차에서만 시험 DB에 더하는 작은 여행 사용자(시드 사용자와 따로, 몰림 여행에 들지 않음).
# 사용자 100001~100300이 여행 하나씩 가지고, 사용자 n의 여행 멤버는 n부터 차례로 1 + (n-1) % 6명(1~6명, 고리로 돎).
# 그래서 한 사람이 든 여행은 평균 3.5개이고 모든 여행의 멤버는 1~6명이다. 여행마다 2일, 하루 3곳, 지역은 돌려 씀.
SMALL_N = 300
SMALL_SQL = f"""
BEGIN;
INSERT INTO users(id, provider, provider_user_id, nickname, created_at)
SELECT 100000 + n, 'loadtest-t739', 't739-' || n, 't739-' || n, now() FROM generate_series(1, {SMALL_N}) n;
INSERT INTO trips(id, user_id, title, start_date, end_date, created_at, updated_at, version)
SELECT 100000 + n, 100000 + n, 't739 작은 여행 ' || n, current_date + 30, current_date + 31,
       now() - n * interval '1 minute', now(), 0 FROM generate_series(1, {SMALL_N}) n;
INSERT INTO trip_members(trip_id, user_id, role, joined_at)
SELECT 100000 + n, 100000 + 1 + ((n - 1 + j) % {SMALL_N}), CASE WHEN j = 0 THEN 'OWNER' ELSE 'EDITOR' END,
       now() - n * interval '1 minute' + j * interval '1 second'
FROM generate_series(1, {SMALL_N}) n CROSS JOIN generate_series(0, 5) j WHERE j < 1 + (n - 1) % 6;
INSERT INTO itineraries(id, trip_id, day_number, date)
SELECT 9000000 + (n - 1) * 2 + d, 100000 + n, d, current_date + 30 + (d - 1)
FROM generate_series(1, {SMALL_N}) n CROSS JOIN generate_series(1, 2) d;
INSERT INTO trip_places(id, itinerary_id, place_name, region, category, latitude, longitude, visit_order, source,
                        google_place_id, visit_start_time, visit_end_time, created_at, version)
SELECT 9500000 + ((n - 1) * 2 + (d - 1)) * 3 + s, 9000000 + (n - 1) * 2 + d, p.name,
       (ARRAY['서울','부산','제주','강릉','경주','여수'])[1 + (n + d + s) % 6], p.category, p.latitude, p.longitude, s - 1, 'NORMAL',
       p.google_place_id, '09:00'::time + (s - 1) * interval '2 hours', '10:00'::time + (s - 1) * interval '2 hours', now(), 0
FROM generate_series(1, {SMALL_N}) n CROSS JOIN generate_series(1, 2) d CROSS JOIN generate_series(1, 3) s
JOIN places p ON p.id = 1 + ((n * 6 + (d - 1) * 3 + s) % 60);
SELECT setval(pg_get_serial_sequence('itineraries', 'id'), (SELECT max(id) FROM itineraries));
SELECT setval(pg_get_serial_sequence('trip_places', 'id'), (SELECT max(id) FROM trip_places));
COMMIT;
ANALYZE users; ANALYZE trips; ANALYZE trip_members; ANALYZE itineraries; ANALYZE trip_places;
"""
CURRENT = {"new": False}


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [request_run] {msg}", flush=True)


_prev_compose = qr.compose_cmd


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    if not CURRENT["new"]:
        return cmd
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


for mod in (hr, hr.sa, hr.sa.h, hr.sa.t16, ir, qr):
    mod.compose_cmd = compose_cmd


def sha256(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# ---------- JAR ----------
def git(*args, cwd=REPO, input=None):
    r = subprocess.run(["git", *args], cwd=cwd, capture_output=True, input=input, check=True)
    return r.stdout


def build_one(name, cands):
    """main 소스에 후보들의 src/main 차이를 얹어 bootJar를 만들고 build/t739/<name>.jar로 복사한다."""
    work = Path(tempfile.mkdtemp(prefix=f"t739-{name}-"))
    try:
        tar = git("archive", "--format=tar", BASE_REF)
        with tarfile.open(fileobj=io.BytesIO(tar)) as tf:
            tf.extractall(work, filter="data")
        for c in cands:
            a, b = CANDIDATES[c]
            diff = git("diff", "--binary", a, b, "--", "src/main")
            subprocess.run(["git", "apply", "--whitespace=nowarn", "-"], cwd=work, input=diff, check=True)
        gw = work / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gw), "bootJar", "-q", "--no-daemon", "-x", "test"], cwd=work, check=True)
        jar = next((work / "build" / "libs").glob("*-SNAPSHOT.jar"))
        JAR_DIR.mkdir(parents=True, exist_ok=True)
        dst = JAR_DIR / f"{name}.jar"
        shutil.copy2(jar, dst)
        return {"name": name, "base": BASE_REF, "candidates": cands, "sha256": sha256(dst), "bytes": dst.stat().st_size,
                "built": datetime.now().isoformat(timespec="seconds")}
    finally:
        shutil.rmtree(work, ignore_errors=True)


def cmd_build_jars(a):
    man = json.loads(MANIFEST.read_text(encoding="utf-8")) if MANIFEST.exists() else {}
    todo = {"base": [], "c1": ["c1"], "c2": ["c2"], "c3": ["c3"]} if not a.set else {"set": [c for c in a.set.split(",") if c]}
    for name, cands in todo.items():
        say(f"JAR {name} 만들기: main {BASE_REF} + {cands}")
        man[name] = build_one(name, cands)
        MANIFEST.write_text(json.dumps(man, ensure_ascii=False, indent=1), encoding="utf-8")
        say(f"JAR {name}: sha256 {man[name]['sha256'][:16]}")


# ---------- 기록(앱 밖) ----------
def watch_start(out):
    """앱 컨테이너 전체 ID로 앱 밖 기록기를 띄운다. 앱과 다른 CPU 묶음(DB·가짜 서버와 같은 곳)에 묶는다."""
    cid = hr.run(["docker", "inspect", "-f", "{{.Id}}", hr.APP], timeout=30).stdout.strip()
    wd = out / "watch"
    wd.mkdir(exist_ok=True)
    hr.run(["docker", "rm", "-f", WATCH_NAME], timeout=60)
    r = hr.run(["docker", "run", "-d", "--name", WATCH_NAME, "--pid=host", "--cpuset-cpus", hr.OTHER_CPUSET, "--cpus", "0.5",
                "-v", "/sys/fs/cgroup:/hostcg:ro", "-v", f"{hr.sa.h.posix(wd)}:/out", "-v", f"{hr.sa.h.posix(HERE)}:/tools:ro",
                WATCH_IMAGE, "python3", "-u", "/tools/outside_watch.py", cid], timeout=120)
    say(f"앱 밖 기록기: rc {r.returncode}")
    return r.returncode == 0


def watch_stop(out):
    (out / "watch" / "STOP").write_text("stop\n", encoding="utf-8")
    time.sleep(4)
    logs = hr.run(["docker", "logs", "--tail", "50", WATCH_NAME], timeout=60)
    (out / "watch" / "watch.log").write_text((logs.stdout or "") + (logs.stderr or ""), encoding="utf-8")
    hr.run(["docker", "rm", "-f", WATCH_NAME], timeout=60)
    # 분석 도구(#733·#737)가 읽는 이름으로 회차 폴더 바로 아래에 둔다.
    for name in ("cpu.jsonl", "rss.jsonl", "threads.jsonl"):
        src = out / "watch" / name
        if src.exists():
            shutil.copy2(src, out / name)


def start_otlp_when_db_runs(stop):
    """T89 harness는 정한 서비스만 올린다. DB 컨테이너가 생기면 가짜 OTLP 수신기를 올린다(앱이 뜨기 전, 첫 전송 60초 전)."""
    while not stop.is_set():
        r = hr.sa.dc("ps", "-q", "db", check=False)
        if r.stdout.strip():
            u = hr.sa.dc("up", "-d", "--no-deps", "otlp", check=False)
            say(f"OTLP 수신기 올림: rc {u.returncode}")
            return
        time.sleep(0.5)


# ---------- DB(앱 밖, 시험 DB) ----------
def psql(sql, timeout=120):
    return hr.sa.psql(sql, timeout=timeout)


def db_shape(out):
    """시험 데이터 모양: 여행마다 멤버 수, 사용자마다 여행 수(멤버 기준)."""
    q = {
        "members_per_trip": "select n, count(*) from (select trip_id, count(*) n from trip_members group by trip_id) x group by n order by n",
        "trips_per_user": "select n, count(*) from (select user_id, count(*) n from trip_members group by user_id) x group by n order by n",
        "users_with_trips": "select count(distinct user_id) from trip_members",
    }
    res = {k: psql(v) for k, v in q.items()}
    (out / "db-shape.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
    return res


def trip_users():
    return [x for x in psql("select user_id from trip_members group by user_id order by user_id").split() if x.isdigit()]


def pgss_dump(out, label):
    rows = psql("select calls, rows, round(total_exec_time::numeric, 1), shared_blks_hit, shared_blks_read, "
                "regexp_replace(left(query, 1500), '\\s+', ' ', 'g') from pg_stat_statements "
                "where query not ilike '%pg_stat_statements%' and dbid = (select oid from pg_database where datname = current_database()) "
                "order by calls desc limit 60")
    (out / f"pgss-{label}.txt").write_text(rows, encoding="utf-8")
    return rows


def explain_trip_list(out, label, user):
    """여행 목록 쿼리(pg_stat_statements 본문, $1 = 사용자)를 EXPLAIN (ANALYZE, BUFFERS)로. 부하가 끝난 뒤에만 부른다."""
    q = psql("select query from pg_stat_statements where query ilike '%from trips t1_0%' and query ilike '%exists%' "
             "and query ilike '%trip_members%' order by calls desc limit 1")
    if not q:
        (out / f"explain-{label}.txt").write_text("목록 쿼리를 찾지 못함\n", encoding="utf-8")
        return
    # $1 = 사용자, 나머지 자리값은 exists 안의 상수(select $2) 하나뿐이다.
    sql = re.sub(r"\$(\d+)", lambda m: str(user) if m.group(1) == "1" else "1", q)
    plan = psql("explain (analyze, buffers, costs off, timing off) " + sql)
    (out / f"explain-{label}.txt").write_text(f"-- 사용자 {user}\n{q}\n\n{plan}\n", encoding="utf-8")


# ---------- k6 여행 목록 단독(M3) ----------
def run_trips(out, users, stop_flag):
    label = "trips"
    hr.run(["docker", "rm", "-f", hr.K6_NAME])
    env = ["-e", "BASE=http://app:8080", "-e", f"RATE={TRIPS_RATE}", "-e", f"DURATION_S={TRIPS_SECS}", "-e", "TEST_JWT_SECRET",
           "-e", "USERS=" + ",".join(users)]
    cmd = ["docker", "run", "--name", hr.K6_NAME, "--network", hr.NETWORK, "--cpuset-cpus", hr.K6_CPUSET, *env,
           "-v", f"{hr.sa.h.posix(LT)}:/lt:ro", hr.K6_IMAGE, "run", "--quiet", "--out", f"json=/tmp/points-{label}.json", TRIPS_SCRIPT]
    t0 = time.time()
    with open(out / f"k6-{label}.log", "w", encoding="utf-8") as logf:
        p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env=dict(os.environ, TEST_JWT_SECRET=hr.sa.test_jwt_secret()))
        while p.poll() is None:
            if stop_flag.is_set() or time.time() - t0 > TRIPS_SECS + 300:
                hr.run(["docker", "kill", hr.K6_NAME])
            time.sleep(2)
    t1 = time.time()
    hr.run(["docker", "cp", f"{hr.K6_NAME}:/tmp/points-{label}.json", str(out / f"points-{label}.json")], timeout=600)
    hr.run(["docker", "rm", "-f", hr.K6_NAME])
    return t0, t1


# ---------- 회차 ----------
def app_env(out, want):
    got = {}
    for k in ("SERVER_TOMCAT_PROCESSOR_CACHE", "APP_PG_STATEMENT_CACHE_QUERIES", "APP_ADMISSION_MAX_QUEUE", "APP_METRICS_OTLP_ENABLED",
              "APP_JAR_PATH", "SPRING_APPLICATION_JSON"):
        got[k] = (hr.run(["docker", "exec", hr.APP, "printenv", k], timeout=30).stdout or "").strip()
    (out / "app-env.json").write_text(json.dumps(got, ensure_ascii=False), encoding="utf-8")
    bad = {k: (got.get(k), v) for k, v in want.items() if got.get(k) != v}
    return got, bad


def prom_has_app_job():
    with urllib.request.urlopen(f"{PROM}/api/v1/status/config", timeout=10) as r:
        yml = json.loads(r.read().decode())["data"]["yaml"]
    return "t89-app" in yml or "/actuator/prometheus" in yml


def wait_until(t, abort):
    while time.time() < t:
        if abort.is_set():
            return False
        time.sleep(0.5)
    return True


def cmd_one(a):
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    jar_name, extra = VARIANTS[a.variant]
    man = json.loads(MANIFEST.read_text(encoding="utf-8"))
    if jar_name not in man or not (JAR_DIR / f"{jar_name}.jar").exists():
        raise SystemExit(f"JAR {jar_name}이 없다. build-jars 먼저")
    if sha256(JAR_DIR / f"{jar_name}.jar") != man[jar_name]["sha256"]:
        raise SystemExit(f"JAR {jar_name}의 sha256이 적어 둔 값과 다르다")
    jar_in = f"/workspace/build/t739/{jar_name}.jar"
    # T89 harness는 띄우기 전에 build/libs의 기본 JAR이 있는지 본다. 실제로 띄우는 것은 APP_JAR_PATH라 그 확인을 비교 JAR로 가리킨다.
    hr.sa.h.JAR = JAR_DIR / f"{jar_name}.jar"
    spring_json = BASE_SPRING_JSON if not extra else BASE_SPRING_JSON[:-1] + "," + ",".join(
        f'"{k}":{json.dumps(v)}' for k, v in extra.items()) + "}"
    if a.kind == "old":
        return cmd_old(a, out, jar_name, jar_in, man)
    CURRENT["new"] = True
    os.environ.update({"QUEUE_MAX_QUEUE": "100", "IDLE_PROCESSOR_CACHE": "200", "IDLE_PG_STATEMENT_CACHE": "256", "T739_JAR": jar_in,
                       "T739_SPRING_JSON": spring_json, "T739_OTLP_DIR": hr.sa.h.posix(out / "otlp")})
    os.environ.pop("HEAP_PROD_SCRAPE", None)  # 운영과 같은 15초 긁기 설정(#710)을 붙이지 않는다. 앱 긁기 없는 설정은 compose.request.yml
    (out / "otlp").mkdir(exist_ok=True)
    hr.set_env(a.cpus)
    stages = M_STAGES if a.kind == "m" else P_STAGES
    rest = REST_S if a.kind == "m" else P_REST_S
    idle_wait = hr.IDLE_WAIT_S
    if a.smoke:  # 도구 확인용(측정 아님): 짧은 단계. 결과는 판정에 쓰지 않는다.
        stages, rest, idle_wait = ("50:60,150:60" if a.kind == "m" else "50:60"), 30, 75
        globals().update(TRIPS_SECS=40)
    say(f"띄우기: {a.kind} {a.variant}(JAR {jar_name}, 설정 {extra or '없음'}), 앱 CPU {a.cpus}")
    server = out / "server"
    started = False
    for attempt in range(1, 4):
        up_stop = threading.Event()
        threading.Thread(target=start_otlp_when_db_runs, args=(up_stop,), daemon=True).start()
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
        finally:
            up_stop.set()
    if not started:
        (out / "SKIPPED.txt").write_text("up 3번 실패\n", encoding="utf-8")
        CURRENT["new"] = False
        return None
    got = hr.verify(a.cpus, out)
    env, bad = app_env(out, {"SERVER_TOMCAT_PROCESSOR_CACHE": "200", "APP_PG_STATEMENT_CACHE_QUERIES": "256", "APP_ADMISSION_MAX_QUEUE": "100",
                             "APP_METRICS_OTLP_ENABLED": "true", "APP_JAR_PATH": jar_in, "SPRING_APPLICATION_JSON": spring_json})
    jar_sha = (hr.run(["docker", "exec", hr.APP, "sha256sum", jar_in], timeout=60).stdout or "").split()
    meta = {"kind": a.kind, "cond": "q100", "variant": a.variant, "jar": jar_name, "jar_sha256_16": jar_sha[0][:16] if jar_sha else None,
            "jar_sha_ok": bool(jar_sha) and jar_sha[0] == man[jar_name]["sha256"], "jar_sources": man[jar_name],
            "extra_settings": extra, "app_env_bad": bad, "app_cpus": a.cpus, "app_cpuset": hr.APP_CPUSET, "other_cpuset": hr.OTHER_CPUSET,
            "k6_cpuset": hr.K6_CPUSET, "stages": stages, "surge2": SURGE2 if a.kind == "m" else None, "rest_s": rest, "idle_wait_s": idle_wait,
            "verify": got, "smoke": bool(a.smoke), "fake_mode": "real", "seed": 712, "host_before": hr.sa.t16.host(),
            "metrics_export": "otlp 60s to fake sink, no scrape", "recorder": "outside_watch (outside app cgroup)",
            "worktree_commit": hr.run(["git", "-C", str(REPO), "rev-parse", "--short", "HEAD"]).stdout.strip()}

    def save_meta():
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")

    save_meta()
    try:
        meta["prom_scrapes_app"] = prom_has_app_job()
    except Exception as e:  # noqa: BLE001
        meta["prom_scrapes_app"] = f"확인 실패 {e!r}"
    save_meta()
    meta["otlp_sink_running"] = bool(hr.run(["docker", "ps", "-q", "-f", "name=trova-t89-otlp-1"], timeout=30).stdout.strip())
    save_meta()
    if not got["ok"] or bad or not meta["jar_sha_ok"] or meta["prom_scrapes_app"] is not False or not meta["otlp_sink_running"]:
        say(f"!!! 옵션·조건 확인 실패: verify {got.get('ok')} env {bad} jar {meta['jar_sha_ok']} 긁기 {meta['prom_scrapes_app']}")
        hr.sr.cmd_down(argparse.Namespace())
        CURRENT["new"] = False
        raise SystemExit("옵션·조건 확인 실패")
    if hr.sa.check_egress(server):
        hr.sr.cmd_down(argparse.Namespace())
        CURRENT["new"] = False
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    meta["db_shape"] = db_shape(out)
    users = trip_users() if a.kind == "p" else []
    if a.kind == "t":
        meta["small_seed"] = psql(SMALL_SQL, timeout=300)[-400:]
        users = [str(100000 + n) for n in range(1, SMALL_N + 1)]
        meta["small_shape"] = {
            "members_per_trip": psql("select c, count(*) from (select count(*) c from trip_members where trip_id > 100000 group by trip_id) x group by c order by c"),
            "trips_per_user": psql("select c, count(*) from (select count(*) c from trip_members where user_id > 100000 group by user_id) x group by c order by c"),
            "in_crowd": psql("select count(*) from trip_members where user_id > 100000 and trip_id <= 100000")}
    meta["trip_users_n"] = len(users)
    if not watch_start(out):
        hr.sr.cmd_down(argparse.Namespace())
        CURRENT["new"] = False
        raise SystemExit("앱 밖 기록기를 띄우지 못함")
    say(f"확인: 힙 {got['max_heap_mib']}MiB, CPU {got['nano_cpus'] / 1e9} cpuset {got['cpuset']}, JAR {meta['jar_sha256_16']}, 긁기 없음")
    stop, abort = threading.Event(), threading.Event()
    threading.Thread(target=hr.health_watch, args=(out, stop, abort), daemon=True).start()
    meta["idle"] = [time.time(), None]
    time.sleep(idle_wait)
    meta["idle"][1] = time.time()
    pushes = out / "otlp" / "pushes.jsonl"
    meta["otlp_pushes_before_load"] = len(pushes.read_text(encoding="utf-8").splitlines()) if pushes.exists() else 0
    save_meta()
    k6 = []
    plan = [("load1", stages, rest)] + ([("load2", SURGE2 if not a.smoke else "150:30", rest)] if a.kind == "m" else [])
    if a.kind == "t":
        plan = []  # 섞은 흐름 없이 쉼 뒤 바로 여행 목록 단독
    for name, st, wait in plan:
        if abort.is_set() or not hr.app_state().get("running"):
            break
        t0, t1 = qr.run_k6(out, name, st, abort)
        k6.append({"name": name, "stages": st, "t0": t0, "t1": t1})
        meta["k6"] = k6
        save_meta()
        if not wait_until(t1 + wait, abort):
            break
    if a.kind in ("p", "t") and not abort.is_set() and hr.app_state().get("running"):
        psql("select pg_stat_statements_reset()")
        t0, t1 = run_trips(out, users, abort)
        meta["trips"] = {"t0": t0, "t1": t1, "rate": TRIPS_RATE, "secs": TRIPS_SECS, "users": len(users)}
        save_meta()
        pgss_dump(out, "trips")
        top = psql("select user_id from trip_members " + ("where user_id > 100000 " if a.kind == "t" else "")
                   + "group by user_id order by count(*) desc, user_id limit 1")
        explain_trip_list(out, "trips", top)
        wait_until(time.time() + 20, abort)
    meta.update({"app_after": hr.app_state(), "crashed": (out / "CRASH.txt").exists(), "host_after": hr.sa.t16.host()})
    tail = hr.run(["docker", "logs", "--tail", "60", hr.APP], timeout=60)
    meta["oom_lines"] = [x for x in ((tail.stdout or "") + (tail.stderr or "")).splitlines() if "OutOfMemoryError" in x][-3:]
    stop.set()
    watch_stop(out)
    meta["otlp_pushes"] = len(pushes.read_text(encoding="utf-8").splitlines()) if pushes.exists() else 0
    save_meta()
    hr.sr.cmd_down(argparse.Namespace())
    egress = hr.sa.egress_summary(server) or {}
    meta["egress_attempts"] = egress.get("egress_attempts")
    save_meta()
    CURRENT["new"] = False
    say(f"회차 끝: {out.name} 꺼짐 {meta['crashed']} OTLP {meta['otlp_pushes']}번")
    if egress.get("egress_attempts"):
        raise SystemExit("STOP_ALL 바깥 호출 0 아님")
    return out


def cmd_old(a, out, jar_name, jar_in, man):
    """지난 환경 그대로(#737 cpu_run 도구 끔 M = #735 queue_run q100 M: 15초 긁기, 2초 docker exec 기록)에 JAR만 같은 것."""
    CURRENT["new"] = False
    os.environ["APP_JAR_PATH"] = jar_in
    if a.smoke:
        ir.M_STAGES, ir.SURGE2, ir.REST_S, hr.IDLE_WAIT_S = "50:60,150:60", "150:30", 30, 20
    say(f"지난 환경 M 회차, JAR {jar_name}")
    r = qr.cmd_one(argparse.Namespace(cond="q100", kind="m", out=str(out), cpus=a.cpus, smoke=False))
    meta_p = out / "meta.json"
    if meta_p.exists():
        meta = json.loads(meta_p.read_text(encoding="utf-8"))
        meta.update({"variant": a.variant, "jar": jar_name, "jar_sources": man[jar_name], "kind_739": "old",
                     "jar_sha_ok": (meta.get("jar_sha256_16") or "") == man[jar_name]["sha256"][:16], "smoke": bool(a.smoke)})
        meta_p.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    os.environ.pop("APP_JAR_PATH", None)
    return r


def ac_online():
    """노트북 전원 어댑터가 꽂혀 있는지(Windows WMI BatteryStatus.PowerOnline). 읽지 못하면 None."""
    r = subprocess.run(["powershell", "-NoProfile", "-Command",
                        "(Get-CimInstance -Namespace root/wmi -ClassName BatteryStatus | Select-Object -First 1).PowerOnline"],
                       capture_output=True, text=True, timeout=60)
    v = (r.stdout or "").strip().lower()
    return True if v == "true" else (False if v == "false" else None)


def ac_watch(out, stop, lost):
    """회차 동안 10초마다 전원을 기록한다. 빠지면 lost를 켜고 k6를 끊는다(그 회차는 버린다)."""
    out.mkdir(parents=True, exist_ok=True)
    while not stop.is_set():
        v = ac_online()
        with open(out / "ac.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "ac_online": v}) + "\n")
        if v is False and not lost.is_set():
            lost.set()
            say("!!! 전원 어댑터가 빠짐: 부하를 끊고 이 회차를 버림")
            hr.run(["docker", "kill", hr.K6_NAME])
        stop.wait(10)


def keep_awake(on):
    """재는 동안만 절전에 들지 않게(이 프로세스가 끝나면 풀림). 전원 설정은 바꾸지 않는다."""
    import ctypes
    flags = 0x80000000 | (0x00000001 | 0x00000002 if on else 0)  # ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED
    return ctypes.windll.kernel32.SetThreadExecutionState(flags)


def cmd_plan(a):
    root = Path(a.out_root).resolve()
    root.mkdir(parents=True, exist_ok=True)
    say(f"절전 막기 켬: {keep_awake(True)}")
    try:
        _plan(a, root)
    finally:
        keep_awake(False)
        say("절전 막기 끔")


def _plan(a, root):
    for i, (kind, variant) in enumerate(PLAN[a.block], start=1):
        if i < a.from_:
            continue
        out = root / f"{a.block}{i:02d}-{kind}-{variant}"
        if (out / "meta.json").exists() and json.loads((out / "meta.json").read_text(encoding="utf-8")).get("egress_attempts") is not None:
            say(f"{out.name} 이미 끝남, 건너뜀")
            continue
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "block": a.block, "n": i, "kind": kind, "variant": variant, "event": "start"}) + "\n")
        if ac_online() is not True:
            raise SystemExit("STOP_ALL 전원 어댑터가 꽂혀 있지 않아 시작하지 않음")
        ac_stop, ac_lost = threading.Event(), threading.Event()
        threading.Thread(target=ac_watch, args=(out, ac_stop, ac_lost), daemon=True).start()
        try:
            cmd_one(argparse.Namespace(kind=kind, variant=variant, out=str(out), cpus=a.cpus, smoke=False))
        except SystemExit as e:
            say(f"{out.name} 멈춤: {e}")
            with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
                f.write(json.dumps({"t": round(time.time(), 1), "n": i, "event": "stopped", "why": str(e)}, ensure_ascii=False) + "\n")
            if "STOP_ALL" in str(e):
                raise
        finally:
            ac_stop.set()
        if ac_lost.is_set():
            bad = root / f"x-{out.name}-ac-lost"
            out.rename(bad)
            with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
                f.write(json.dumps({"t": round(time.time(), 1), "n": i, "event": "ac_lost", "moved": bad.name}, ensure_ascii=False) + "\n")
            raise SystemExit(f"STOP_ALL 전원이 빠져 {out.name}을 버리고 멈춤")
        with open(root / "plan.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps({"t": round(time.time(), 1), "block": a.block, "n": i, "event": "end"}) + "\n")
        time.sleep(30)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build-jars")
    b.add_argument("--set", default="")
    o = sub.add_parser("one")
    o.add_argument("--kind", choices=["m", "p", "old", "t"], required=True)
    o.add_argument("--variant", choices=list(VARIANTS), required=True)
    o.add_argument("--out", required=True)
    o.add_argument("--cpus", default="0.35")
    o.add_argument("--smoke", action="store_true", help="도구 확인용 짧은 회차(측정 아님)")
    pl = sub.add_parser("plan")
    pl.add_argument("--block", choices=list(PLAN), required=True)
    pl.add_argument("--out-root", required=True)
    pl.add_argument("--from", dest="from_", type=int, default=1)
    pl.add_argument("--cpus", default="0.35")
    a = p.parse_args()
    for f in (sys.stdout, sys.stderr):
        if hasattr(f, "reconfigure"):
            f.reconfigure(encoding="utf-8", errors="replace")
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    {"build-jars": cmd_build_jars, "one": cmd_one, "plan": cmd_plan}[a.cmd](a)


if __name__ == "__main__":
    main()

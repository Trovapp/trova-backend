"""가짜 외부 API를 운영 기록 분포에 맞춘 시험(#712) Windows 서버 도구. 표준 라이브러리만.
지난 시험의 server_all.py(그리고 그것이 부르는 T16·T89 도구)를 import해서 쓰고 고치지 않는다. compose에 compose.real.yml 한 겹만 더 덮는다.

  python server_real.py build-jars                                         전후 비교 JAR 두 개(after, before)를 만들어 이름으로 등록(4.9)
  python server_real.py up --mode real|fixed [--jar after|before] [--seed 712] [--out <폴더>]
      묶음 하나 띄우기(지난 up과 같고 가짜 외부 API와 JAR만 다름). 띄운 뒤 앱 컨테이너 안 JAR의 sha256이 등록값과 같은지 확인한다
  python server_real.py sampler                                            지난 sampler 그대로(다른 창)
  python server_real.py scenario --name s2|s3                              지금부터 시각표 넣기(손으로 돌릴 때)
  python server_real.py collect                                            가짜 서버 기록·시험 DB 호출 기록 거두기(down 앞에)
  python server_real.py down                                               거둔 뒤 내림
  python server_real.py night [--bundles fixed-1,real-1,fixed-2,real-2,s2,s3]
      밤 연속 실행(맥 run_mac_real.sh --bundle all과 짝). 신호는 지난 시험의 night_signal.py와 같다(사용자 750의 찜 폴더 이름,
      준비 t7r-<묶음>, 끝남 t7d-<묶음>). s2·s3은 맥이 k6를 시작하기 직전에 만드는 시작 폴더 t7s-<묶음>을 2초마다 보고
      그 순간부터 가짜 서버에 시각표를 넣는다(README 4.4).

시험 서버·가짜 외부 API·시험 DB만 쓴다. 운영 서버·운영 DB·실제 외부 API는 쓰지 않는다. 비밀값은 출력하지 않는다.
"""
import argparse
import hashlib
import io
import json
import shutil
import tarfile
import tempfile
import os
import subprocess
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
ALL = BASE.parent / "2026-12-30-all-features" / "tools"
sys.path.insert(0, str(ALL))
import server_all as sa  # noqa: E402  지난 시험 도구(고치지 않음)

OVERRIDE = HERE / "compose.real.yml"
MOCK_CONTROL = "http://127.0.0.1:19386"  # T89 compose가 가짜 서버 제어 포트를 127.0.0.1에만 공개한 주소
_prev_compose = sa.compose_cmd

# 시각표(재기 전에 고정, README 3절). at_s는 맥의 시작 신호를 본 순간부터 초. 맥은 사용자 100명을 10초에 걸쳐 올리고 900초 유지한다.
SCENARIOS = {
    "s2": [{"at_s": 0, "name": "before", "overlay": {}},
           {"at_s": 310, "name": "gemini-slow-x10", "overlay": {"slow": {"gemini": 10}}},
           {"at_s": 610, "name": "after", "overlay": {}}],
    "s3": [{"at_s": 0, "name": "before", "overlay": {}},
           {"at_s": 310, "name": "fail30-gemini-google", "overlay": {"fail": {"gemini": 0.3, "google": 0.3}}},
           {"at_s": 610, "name": "after", "overlay": {}}],
}
# 묶음 → (가짜 외부 API 모드, JAR). after = 지금 main(#714 고친 뒤), before = #714·#720의 여행 쓰기 파일만 되돌린 것(4.9).
BUNDLES = {"fixed-1": ("fixed", "after"), "real-1": ("real", "after"), "fixed-2": ("fixed", "after"), "real-2": ("real", "after"),
           "before-1": ("real", "before"), "before-2": ("real", "before"), "s2": ("real", "after"), "s3": ("real", "after")}
# 순서(README 5절): 전후(before·real)와 고정·실제(fixed·real)가 밤의 앞뒤에 고르게 놓이게 한다. 자리 평균이 셋 다 3.5다.
NIGHT_ORDER = ["before-1", "real-1", "fixed-1", "fixed-2", "real-2", "before-2", "s2", "s3"]

# 전후 비교 JAR(4.9). after는 AFTER_REF 그대로, before는 AFTER_REF에서 아래 파일만 BEFORE_REF의 것으로 바꾼다.
AFTER_REF = "773c2bff"   # main: #714(439424d9), #720(51a9e043), #718 포함
BEFORE_REF = "a7967fd9"  # #714 머지 직전 main
TRIP_WRITE_FILES = [  # git log a7967fd9..773c2bff -- src/main 에서 #714·#720만 바꾼 파일(#718과 겹치지 않음)
    "src/main/java/com/trova/backend/controller/TripController.java",
    "src/main/java/com/trova/backend/service/TripService.java",
    "src/main/java/com/trova/backend/service/TripChanges.java",
    "src/main/java/com/trova/backend/repository/ItineraryRepository.java",
    "src/main/java/com/trova/backend/repository/NotificationRepository.java",
    "src/main/java/com/trova/backend/repository/TripPlaceRepository.java",
    "src/main/java/com/trova/backend/repository/TripReplanJobRepository.java",
    "src/main/java/com/trova/backend/repository/TripRepository.java",
    "src/main/java/com/trova/backend/repository/TripShareLinkRepository.java",
]
JAR_NAMES = {"after": "t712-after", "before": "t712-before"}


def compose_cmd(config, external):
    cmd = _prev_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


sa.compose_cmd = compose_cmd
sa.h.compose_cmd = compose_cmd
sa.t16.compose_cmd = compose_cmd


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [server_real] {msg}", flush=True)


def set_mode(mode, seed):
    os.environ["T712_MODE"] = mode
    os.environ["T712_SEED"] = str(seed)


def mock(path, body=None, timeout=10):
    req = urllib.request.Request(MOCK_CONTROL + path, data=None if body is None else json.dumps(body).encode(),
                                 method="GET" if body is None else "POST", headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def git(*args, binary=False):
    r = subprocess.run(["git", "-C", str(sa.t16.REPO), "-c", "core.autocrlf=false", *args], capture_output=True, check=True)
    return r.stdout if binary else r.stdout.decode("utf-8").strip()


def check_trip_files():
    """되돌릴 파일이 #714·#720만 바꾼 것인지 git으로 확인한다. 다르면 멈춘다."""
    changed = git("diff", "--name-only", BEFORE_REF, AFTER_REF, "--", "src/main").splitlines()
    touched = set()
    for c in git("log", "--format=%h", f"{BEFORE_REF}..{AFTER_REF}", "--", *TRIP_WRITE_FILES).splitlines():
        touched.add(git("log", "-1", "--format=%s", c))
    others = [f for f in changed if f not in TRIP_WRITE_FILES]
    other_commits = git("log", "--format=%h", f"{BEFORE_REF}..{AFTER_REF}", "--", *others).splitlines() if others else []
    trip_commits = git("log", "--format=%h", f"{BEFORE_REF}..{AFTER_REF}", "--", *TRIP_WRITE_FILES).splitlines()
    if set(trip_commits) & set(other_commits):
        raise SystemExit(f"되돌릴 파일을 바꾼 커밋이 다른 파일도 바꿈: {set(trip_commits) & set(other_commits)}")
    say(f"되돌릴 파일 {len(TRIP_WRITE_FILES)}개를 바꾼 커밋: {trip_commits} ({sorted(touched)})")
    say(f"그 밖에 바뀐 src/main 파일 {len(others)}개를 바꾼 커밋(양쪽 같음): {other_commits}")
    return trip_commits, other_commits


def build_one(name, revert):
    """git archive AFTER_REF → (before면 파일 되돌림) → bootJar → build/libs/trova-backend-<이름>.jar, T16 상태에 이름으로 등록."""
    work = Path(tempfile.mkdtemp(prefix="t712-"))
    try:
        with tarfile.open(fileobj=io.BytesIO(git("archive", "--format=tar", AFTER_REF, binary=True))) as tf:
            tf.extractall(work, filter="data") if hasattr(tarfile, "data_filter") else tf.extractall(work)
        if revert:
            for f in TRIP_WRITE_FILES:
                (work / f).write_bytes(git("show", f"{BEFORE_REF}:{f}", binary=True))
        say(f"JAR 빌드 {name}(bootJar)")
        gradle = work / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradle), "--no-daemon", "-q", "bootJar"], cwd=work, check=True, timeout=1800)
        named = sa.h.JAR.with_name(f"trova-backend-{JAR_NAMES[name]}.jar")
        named.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / "build" / "libs" / "trova-backend-0.0.1-SNAPSHOT.jar", named)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    full = hashlib.sha256(named.read_bytes()).hexdigest()
    ref = AFTER_REF if not revert else f"{AFTER_REF} + {BEFORE_REF}의 여행 쓰기 파일 {len(TRIP_WRITE_FILES)}개"
    st = sa.t16.load()
    st.setdefault("jars", {})[JAR_NAMES[name]] = {"ref": ref, "ref_short": AFTER_REF if not revert else f"{AFTER_REF}-trip@{BEFORE_REF}",
                                                  "jar_sha256_16": full[:16], "jar_sha256": full, "file": named.name,
                                                  "built": datetime.now().isoformat(timespec="seconds")}
    sa.t16.save(st)
    say(f"{name}: {named.name} sha256 {full[:16]}")


def cmd_build_jars(a):
    check_trip_files()
    for name in (a.only.split(",") if a.only else ["after", "before"]):
        build_one(name, revert=(name == "before"))


def verify_jar(name):
    """앱 컨테이너가 실제로 띄운 JAR가 등록한 것인지: 컨테이너 안 APP_JAR_PATH와 그 파일의 sha256."""
    want = (sa.t16.load().get("jars") or {}).get(JAR_NAMES[name]) or {}
    r = subprocess.run(["docker", "exec", "trova-t89-app-1", "sh", "-c", 'echo "$APP_JAR_PATH"; sha256sum "$APP_JAR_PATH"'],
                       capture_output=True, text=True, check=False, timeout=60)
    lines = (r.stdout or "").split()
    path, got = (lines[0], lines[1]) if len(lines) >= 2 else ("", "")
    ok = bool(want) and got == want.get("jar_sha256") and path.endswith(want.get("file", "?"))
    return {"name": name, "file": want.get("file"), "ref": want.get("ref"), "jar_sha256": want.get("jar_sha256"),
            "container_jar_path": path, "container_sha256": got, "ok": ok}


def cmd_up(a):
    set_mode(a.mode, a.seed)
    jar_name = JAR_NAMES[a.jar]
    if not (sa.t16.load().get("jars") or {}).get(jar_name):
        raise SystemExit(f"JAR {jar_name}가 없습니다. server_real.py build-jars를 먼저 하세요")
    out = a.out or str(BASE / "raw" / f"{datetime.now():%Y%m%d-%H%M}-{a.mode}-{a.jar}" / "server")
    orig = sa.t16.cmd_up
    sa.t16.cmd_up = lambda ns: orig(argparse.Namespace(**{**vars(ns), "jar": jar_name}))  # 지난 server_all은 JAR 이름을 넘기지 않는다
    try:
        sa.cmd_up(argparse.Namespace(limits="relaxed", db_latency_ms=31, bind_ip=a.bind_ip, out=out, smoke=a.smoke))
    finally:
        sa.t16.cmd_up = orig
    jar = verify_jar(a.jar)
    meta_p = Path(out) / "meta.json"
    meta = json.loads(meta_p.read_text(encoding="utf-8"))
    meta["real_external_712"] = {"mode": a.mode, "seed": str(a.seed), "override": OVERRIDE.name, "fake": "tools/fake_real.py",
                                 "pipeline": "tools/fake_pipeline_real.py", "jar": jar}
    meta_p.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    if not jar["ok"]:
        raise SystemExit(f"앱이 띄운 JAR가 등록한 {jar_name}와 다름: {jar['container_jar_path']} {jar['container_sha256'][:16]}")
    got = mock("/__real")
    if got.get("mode") != a.mode or str(got.get("seed")) != str(a.seed):
        raise SystemExit(f"가짜 서버 모드가 다름: {got.get('mode')} / {got.get('seed')}")
    say(f"준비 끝({a.mode}, JAR {a.jar} {jar['jar_sha256'][:16]}, 씨앗 {a.seed}). 결과 폴더 {out}")
    return out


def cmd_scenario(a):
    got = mock("/__scenario", {"phases": SCENARIOS[a.name]})
    say(f"시각표 {a.name} 넣음 t0={got['t0']:.1f}")
    return got


def cmd_collect(a=None):
    """가짜 서버의 종류별 기록과 시험 DB api_call_logs(지어낸 데이터)를 묶음 결과 폴더에 남긴다."""
    out = Path(sa.load().get("out") or ".")
    try:
        (out / "fake-real.json").write_text(json.dumps(mock("/__real"), ensure_ascii=False, indent=1), encoding="utf-8")
        (out / "fake-stats.json").write_text(json.dumps(mock("/__stats"), ensure_ascii=False, indent=1), encoding="utf-8")
    except OSError as e:
        say(f"가짜 서버 기록을 못 읽음: {type(e).__name__}")
    sql = ("COPY (SELECT provider, operation, extract(epoch from created_at)::bigint AS t, latency_ms, success, "
           "coalesce(attempts, 1) AS attempts, coalesce(waited_ms, 0) AS waited_ms, left(coalesce(error_message, ''), 80) AS err "
           "FROM api_call_logs ORDER BY id) TO STDOUT WITH CSV HEADER")
    r = sa.dc("exec", "-T", "db", "psql", "-U", "loadtest", "-d", "loadtest", "-X", "-q", "-c", sql, check=False, timeout=300)
    if r.returncode == 0:
        import gzip
        with gzip.open(out / "api-call-logs.csv.gz", "wt", encoding="utf-8") as f:
            f.write(r.stdout)
        say(f"시험 DB 호출 기록 {max(0, r.stdout.count(chr(10)) - 1)}줄")
    else:
        say("시험 DB 호출 기록을 못 읽음")


def cmd_down(a):
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    cmd_collect()
    sa.cmd_down(argparse.Namespace())


def psql(sql):
    return sa.psql(sql)


def cmd_night(a):
    root = Path(a.out_root) if a.out_root else BASE / "raw" / f"{datetime.now():%Y%m%d-%H%M}-night"
    root.mkdir(parents=True, exist_ok=True)
    log = root / "night.jsonl"

    def note(**kv):
        kv["t"] = round(time.time(), 1)
        with open(log, "a", encoding="utf-8") as f:
            f.write(json.dumps(kv, ensure_ascii=False) + "\n")
        say(json.dumps(kv, ensure_ascii=False))

    for bundle in a.bundles.split(","):
        mode, jar = ("real", "before" if "before" in bundle else "after") if bundle.startswith("check") else BUNDLES[bundle]
        out = root / bundle / "server"
        started = False
        for attempt in range(1, 4):
            try:
                cmd_up(argparse.Namespace(mode=mode, jar=jar, seed=a.seed, out=str(out), bind_ip=a.bind_ip, smoke=a.smoke))
                started = True
                break
            except SystemExit as e:
                note(bundle=bundle, event="up_failed", attempt=attempt, reason=str(e))
                try:
                    sa.cmd_down(argparse.Namespace())
                except Exception as e2:  # noqa: BLE001  다음 시도를 막지 않는다
                    note(bundle=bundle, event="down_after_up_failed", reason=repr(e2))
                time.sleep(120)
        if not started:
            note(bundle=bundle, event="skipped", reason="up 3번 실패")
            continue
        if sa.check_egress(out):
            note(bundle=bundle, event="STOP_ALL", reason="바깥 호출 0 아님(띄운 직후)")
            cmd_down(argparse.Namespace())
            return
        psql(f"INSERT INTO bookmark_folders(user_id, name, color, created_at) VALUES ({sa.SIGNAL_USER}, 't7r-{bundle}', '#000000', now())")
        note(bundle=bundle, event="ready", mode=mode, jar=jar, out=str(out))
        sampler = subprocess.Popen([sys.executable, str(Path(__file__)), "sampler"], stdout=open(out / "sampler.log", "a"),
                                   stderr=subprocess.STDOUT, env=dict(os.environ))
        end = time.time() + a.bundle_timeout_min * 60
        result, down_since, stop_all, scenario_set = "timeout", None, False, bundle not in SCENARIOS
        while time.time() < end:
            time.sleep(2 if not scenario_set else 10)
            if (out / "EGRESS-ALERT.txt").exists():
                result, stop_all = "STOP_ALL 바깥 호출 0 아님", True
                break
            if not sa.app_running():
                down_since = down_since or time.time()
                if time.time() - down_since > 60:
                    result = "app_down"
                    break
                continue
            down_since = None
            if not scenario_set and psql(f"SELECT count(*) FROM bookmark_folders WHERE user_id = {sa.SIGNAL_USER} "
                                         f"AND name = 't7s-{bundle}'") == "1":
                got = cmd_scenario(argparse.Namespace(name=bundle))
                note(bundle=bundle, event="scenario_set", t0=got["t0"], phases=SCENARIOS[bundle])
                scenario_set = True
            if psql(f"SELECT count(*) FROM bookmark_folders WHERE user_id = {sa.SIGNAL_USER} AND name = 't7d-{bundle}'") == "1":
                result = "done"
                break
        sa.stop_tree(sampler)
        cmd_down(argparse.Namespace())
        if sa.check_egress(out):
            result, stop_all = "STOP_ALL 바깥 호출 0 아님", True
        note(bundle=bundle, event="end", result=result)
        if stop_all:
            (root / "NIGHT-STOPPED.txt").write_text(f"{bundle}: {result}\n", encoding="utf-8")
            return
    note(event="night_done")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    u = sub.add_parser("up")
    u.add_argument("--mode", choices=["real", "fixed"], required=True)
    u.add_argument("--jar", choices=sorted(JAR_NAMES), default="after")
    u.add_argument("--seed", default="712")
    u.add_argument("--out", default="")
    u.add_argument("--bind-ip", default="0.0.0.0")
    u.add_argument("--smoke", action="store_true", help="도구 확인용(측정 아님). 남은 메모리 조건을 낮춘다")
    bj = sub.add_parser("build-jars")
    bj.add_argument("--only", default="", help="after 또는 before만")
    sub.add_parser("sampler")
    s = sub.add_parser("scenario")
    s.add_argument("--name", choices=sorted(SCENARIOS), required=True)
    sub.add_parser("collect")
    sub.add_parser("down")
    n = sub.add_parser("night")
    n.add_argument("--bundles", default=",".join(NIGHT_ORDER))
    n.add_argument("--seed", default="712")
    n.add_argument("--bind-ip", default="0.0.0.0")
    n.add_argument("--out-root", default="")
    n.add_argument("--bundle-timeout-min", type=int, default=45)
    n.add_argument("--smoke", action="store_true", help="도구 확인용(측정 아님). 남은 메모리 조건을 낮춘다")
    a = p.parse_args()
    os.environ.setdefault("T712_MODE", "real")
    os.environ.setdefault("T712_SEED", "712")
    if a.cmd == "sampler":
        return sa.cmd_sampler(a)
    {"build-jars": cmd_build_jars, "up": cmd_up, "scenario": cmd_scenario, "collect": cmd_collect, "down": cmd_down, "night": cmd_night}[a.cmd](a)


if __name__ == "__main__":
    main()

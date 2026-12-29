"""요청 도착 모양 시험(#698) 두 대 구성의 Windows 서버 도구(표준 라이브러리만). T89 harness.py를 import해서 쓰고, 그 파일은 고치지 않는다.

  python server.py build [--ref cbc63d80]   그 커밋의 소스만 git archive로 꺼내 JAR를 만들고(작업 폴더 변경이 섞이지 않게)
                                            build/libs에 놓은 뒤 앱 이미지를 만든다. 커밋과 JAR 해시는 레포 밖 상태 파일에 남긴다.
  python server.py build --ref X --save-as before   #703: 위와 같이 빌드한 JAR를 build/libs/trova-backend-before.jar로도 남긴다(전후 두 JAR).
  python server.py up --jar before          #703: 그 JAR로 띄운다(APP_JAR_PATH). 이름을 주지 않으면 마지막 build의 JAR.
  python server.py up                       구성 A(운영 크기 CPU 2·956MiB·힙 144m)·가짜 외부 API·DB 지연 31ms·seed prod10x로 띄운다.
                                            T89 compose + compose.access-log.yml(접근 기록만 더함). 결과는 raw/<시각>/server.
                                            띄운 뒤 가짜 외부 API·관문 호출 수를 external-before.json에 남긴다.
  python server.py sampler                  T89 sampler.py를 이 결과 폴더로 돌린다(다른 창, Ctrl+C로 멈춤).
  python server.py down                     호출 수를 external-after.json에 남기고 내린 뒤(접근 기록이 이때 다 써진다) 큰 기록을 gzip.
  python server.py report --mac <맥 결과 폴더> [--mac ...]   analyze.py report로 summary.md
운영 서버·운영 DB·실제 외부 API는 쓰지 않는다(가짜 외부 API, 키는 자리값). 앱 포트 18080만 맥 접속용으로 연다.
"""
import argparse
import gzip
import hashlib
import io
import json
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
BASE = HERE.parent
T89 = HERE.parents[1] / "2026-12-split-machine" / "reproduce"
sys.path.insert(0, str(T89))
import harness as h  # noqa: E402  T89 도구 재사용(파일은 고치지 않음)

REPO = h.REPO
STATE = h.STATE_DIR / "arrival-698.json"
OVERRIDE = HERE / "compose.access-log.yml"
MOCK = "http://127.0.0.1:19386/__stats"
_orig_compose = h.compose_cmd


def compose_cmd(config, external):
    cmd = _orig_compose(config, external)
    i = cmd.index("-p")
    return cmd[:i] + ["-f", str(OVERRIDE)] + cmd[i:]


h.compose_cmd = compose_cmd


def say(msg):
    print(f"{datetime.now():%H:%M:%S} [server] {msg}", flush=True)


def load():
    return json.loads(STATE.read_text(encoding="utf-8")) if STATE.exists() else {}


def save(d):
    STATE.parent.mkdir(parents=True, exist_ok=True)
    STATE.write_text(json.dumps(d, ensure_ascii=False, indent=1), encoding="utf-8")


def get_json(url):
    try:
        with urllib.request.urlopen(url, timeout=5) as r:
            return json.loads(r.read() or b"null")
    except Exception as e:
        return {"error": type(e).__name__}


def calls():
    return {"at": datetime.now().isoformat(timespec="seconds"), "mock": get_json(MOCK), "gate": get_json(h.GATE + "/status")}


MIN_AVAIL_MB = 8000       # 띄우기 전(코디네이터와 정한 기준, README 조건)
CASE_MIN_AVAIL_MB = 4500  # 측정 중. 이보다 내려간 시각의 경우는 빼고 다시 잰다


def host():
    """남은 메모리(MB)·에뮬레이터 프로세스 수·CPU %(한 번 읽기). PC 이름·경로는 남기지 않는다."""
    def typeperf(counter):
        try:
            r = subprocess.run(["typeperf", counter, "-sc", "1"], capture_output=True, timeout=30)
        except (OSError, subprocess.TimeoutExpired):
            return None
        for line in (r.stdout or b"").decode("utf-8", errors="replace").splitlines():
            parts = line.replace('"', "").split(",")
            if len(parts) == 2:
                try:
                    return round(float(parts[1]), 1)
                except ValueError:
                    pass
        return None
    try:
        tl = subprocess.run(["tasklist", "/FO", "CSV", "/NH"], capture_output=True, timeout=30).stdout.decode("utf-8", "replace").lower()
        emu = sum(1 for line in tl.splitlines() if line.startswith('"qemu-system-x86_64.exe"') or line.startswith('"emulator.exe"'))
    except (OSError, subprocess.TimeoutExpired):
        emu = None
    return {"t": round(time.time(), 1), "avail_mb": typeperf(r"\Memory\Available MBytes"), "emulators": emu,
            "cpu_pct": typeperf(r"\Processor(_Total)\% Processor Time")}


def host_watch(out, stop):
    with open(Path(out, "host.jsonl"), "a", encoding="utf-8") as f:
        while not stop.is_set():
            h_ = host()
            h_["ok"] = h_["emulators"] == 0 and (h_["avail_mb"] or 0) >= CASE_MIN_AVAIL_MB
            f.write(json.dumps(h_) + "\n")
            f.flush()
            if not h_["ok"]:
                say(f"호스트 조건 벗어남: {h_} (이 시각의 경우는 빼고 다시 잰다)")
            stop.wait(10)


def cmd_build(a):
    sha = subprocess.run(["git", "-C", str(REPO), "rev-parse", "--short", a.ref], capture_output=True, text=True, check=True).stdout.strip()
    work = Path(tempfile.mkdtemp(prefix="arrival698-"))
    try:
        say(f"소스 꺼내기 {sha}")
        tar = subprocess.run(["git", "-C", str(REPO), "-c", "core.autocrlf=false", "archive", "--format=tar", a.ref],
                             capture_output=True, check=True).stdout
        # 윈도우 기본 tar(bsdtar)는 이 묶음 풀기에 실패했다(2026-12-29). 파이썬 tarfile로 푼다.
        with tarfile.open(fileobj=io.BytesIO(tar)) as tf:
            tf.extractall(work, filter="data") if hasattr(tarfile, "data_filter") else tf.extractall(work)
        say("JAR 빌드(bootJar)")
        gradle = work / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradle), "--no-daemon", "-q", "bootJar"], cwd=work, check=True, timeout=1800)
        jar = work / "build" / "libs" / "trova-backend-0.0.1-SNAPSHOT.jar"
        h.JAR.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(jar, h.JAR)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    digest = hashlib.sha256(h.JAR.read_bytes()).hexdigest()[:16]
    say(f"JAR {h.JAR} sha256:{digest}")
    say("앱 이미지 빌드")
    env = dict(os.environ, CERT_DIR=".", GATE_STATE_DIR=".", EVIDENCE_DIR=".", SECRETS_FILE=str(T89 / "secrets.fake.env"))
    subprocess.run(compose_cmd("a", "fake") + ["build", "app"], env=env, check=True)
    st = {**load(), "ref": a.ref, "ref_short": sha, "jar_sha256_16": digest, "built": datetime.now().isoformat(timespec="seconds")}
    if a.save_as:
        named = h.JAR.with_name(f"trova-backend-{a.save_as}.jar")
        shutil.copyfile(h.JAR, named)
        st.setdefault("jars", {})[a.save_as] = {"ref": a.ref, "ref_short": sha, "jar_sha256_16": digest, "file": named.name}
        say(f"전후 비교용 JAR {named.name}({sha})")
    save(st)


def cmd_up(a):
    st = load()
    if not st.get("ref"):
        raise SystemExit("server.py build를 먼저 하세요")
    hs = host()
    say(f"호스트: 남은 메모리 {hs['avail_mb']}MB, 에뮬레이터 {hs['emulators']}개, CPU {hs['cpu_pct']}%")
    if hs["emulators"] != 0 or (hs["avail_mb"] or 0) < MIN_AVAIL_MB:
        raise SystemExit(f"측정 조건이 맞지 않아 띄우지 않음(에뮬레이터 0개, 남은 메모리 {MIN_AVAIL_MB}MB 이상이어야 함)")
    out = Path(a.out) if a.out else BASE / "raw" / f"{datetime.now():%Y%m%d-%H%M}" / "server"
    jar = None
    if a.jar:
        jar = (st.get("jars") or {}).get(a.jar)
        if not jar or not h.JAR.with_name(jar["file"]).exists():
            raise SystemExit(f"JAR '{a.jar}'가 없습니다. server.py build --ref <커밋> --save-as {a.jar}를 먼저 하세요")
        # compose의 APP_JAR_PATH(레포가 /workspace에 붙는다). harness는 os.environ을 compose에 넘긴다.
        os.environ["APP_JAR_PATH"] = "/workspace/build/libs/" + jar["file"]
        st = {**st, "ref": jar["ref"], "ref_short": jar["ref_short"], "jar_sha256_16": jar["jar_sha256_16"]}
        say(f"JAR {jar['file']}({jar['ref_short']})로 띄움")
    ns = argparse.Namespace(config="a", external="fake", google_cap=0, db_latency_ms=a.db_latency_ms, bind_ip=a.bind_ip, out=str(out),
                            seed="prod10x", **{k: None for k in h.SEED_KEYS})
    h.cmd_up(ns)
    (out / "external-before.json").write_text(json.dumps(calls(), ensure_ascii=False, indent=1), encoding="utf-8")
    (out / "host-before-up.json").write_text(json.dumps(hs), encoding="utf-8")
    meta = json.loads((out / "meta.json").read_text(encoding="utf-8"))
    meta.update({"arrival_698": {"app_ref": st["ref"], "app_ref_short": st["ref_short"], "jar_sha256_16_built": st["jar_sha256_16"],
                                 "override": OVERRIDE.name, "access_log": "evidence/access.log",
                                 "jar_name": a.jar or None, "jar_path": os.environ.get("APP_JAR_PATH") if a.jar else None,
                                 "retry_after_jitter_env": os.environ.get("APP_ADMISSION_RETRY_AFTER_JITTER_SECONDS")}})
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    save({**st, "out": str(out)})
    say(f"준비 끝. 결과 폴더 {out}. 다른 창에서 python {Path(__file__).name} sampler")


def cmd_sampler(a):
    out = load().get("out")
    if not out:
        raise SystemExit("up을 먼저 하세요")
    stop = threading.Event()
    threading.Thread(target=host_watch, args=(out, stop), daemon=True).start()
    try:
        subprocess.run([sys.executable, str(T89 / "sampler.py"), "--out", out])
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()


def gz(path):
    if path.exists():
        with open(path, "rb") as src, gzip.open(str(path) + ".gz", "wb", compresslevel=9) as dst:
            shutil.copyfileobj(src, dst)
        path.unlink()


def cmd_down(a):
    out = load().get("out")
    if out:
        Path(out, "external-after.json").write_text(json.dumps(calls(), ensure_ascii=False, indent=1), encoding="utf-8")
    h.cmd_down(a)
    if out:
        for p in [Path(out, "server-samples.jsonl"), Path(out, "evidence", "access.log")] + sorted(Path(out, "evidence").glob("gc.log*")):
            if p.suffix != ".gz":
                gz(p)
        say(f"내림. 큰 기록은 gzip: {out}")


def cmd_report(a):
    out = a.server or load().get("out")
    subprocess.run([sys.executable, str(HERE / "analyze.py"), "report", "--server", out, "--out", str(Path(out).parent / "summary.md")]
                   + [x for m in a.mac for x in ("--mac", m)], check=True, env=dict(os.environ, PYTHONIOENCODING="utf-8"))


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("--ref", default="cbc63d80")
    b.add_argument("--save-as", default="", help="#703: JAR를 build/libs/trova-backend-<이름>.jar로도 남김(before·after)")
    u = sub.add_parser("up")
    u.add_argument("--db-latency-ms", type=int, default=31, help="운영 Supabase 왕복(31.5ms, 2026-11-04 실측, ADR 0036)")
    u.add_argument("--bind-ip", default="0.0.0.0")
    u.add_argument("--out", default="")
    u.add_argument("--jar", default="", help="#703: build --save-as로 남긴 JAR 이름(before·after)")
    sub.add_parser("sampler")
    sub.add_parser("down")
    r = sub.add_parser("report")
    r.add_argument("--mac", action="append", required=True)
    r.add_argument("--server", default="")
    a = p.parse_args()
    {"build": cmd_build, "up": cmd_up, "sampler": cmd_sampler, "down": cmd_down, "report": cmd_report}[a.cmd](a)


if __name__ == "__main__":
    main()

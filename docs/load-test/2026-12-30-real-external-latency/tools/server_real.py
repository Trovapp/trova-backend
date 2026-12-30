"""가짜 외부 API를 운영 기록 분포에 맞춘 시험(#712) Windows 서버 도구. 표준 라이브러리만.
지난 시험의 server_all.py(그리고 그것이 부르는 T16·T89 도구)를 import해서 쓰고 고치지 않는다. compose에 compose.real.yml 한 겹만 더 덮는다.

  python server_real.py up --mode real|fixed [--seed 712] [--out <폴더>]   묶음 하나 띄우기(지난 up과 같고 가짜 외부 API만 다름)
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
import json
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
BUNDLES = {"fixed-1": "fixed", "real-1": "real", "fixed-2": "fixed", "real-2": "real", "s2": "real", "s3": "real"}
NIGHT_ORDER = ["fixed-1", "real-1", "fixed-2", "real-2", "s2", "s3"]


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


def cmd_up(a):
    set_mode(a.mode, a.seed)
    out = a.out or str(BASE / "raw" / f"{datetime.now():%Y%m%d-%H%M}-{a.mode}" / "server")
    sa.cmd_up(argparse.Namespace(limits="relaxed", db_latency_ms=31, bind_ip=a.bind_ip, out=out, smoke=a.smoke))
    meta_p = Path(out) / "meta.json"
    meta = json.loads(meta_p.read_text(encoding="utf-8"))
    meta["real_external_712"] = {"mode": a.mode, "seed": str(a.seed), "override": OVERRIDE.name, "fake": "tools/fake_real.py",
                                 "pipeline": "tools/fake_pipeline_real.py"}
    meta_p.write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    got = mock("/__real")
    if got.get("mode") != a.mode or str(got.get("seed")) != str(a.seed):
        raise SystemExit(f"가짜 서버 모드가 다름: {got.get('mode')} / {got.get('seed')}")
    say(f"준비 끝({a.mode}, 씨앗 {a.seed}). 결과 폴더 {out}")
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
        mode = "real" if bundle.startswith("check") else BUNDLES[bundle]
        out = root / bundle / "server"
        started = False
        for attempt in range(1, 4):
            try:
                cmd_up(argparse.Namespace(mode=mode, seed=a.seed, out=str(out), bind_ip=a.bind_ip, smoke=a.smoke))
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
        note(bundle=bundle, event="ready", mode=mode, out=str(out))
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
    u.add_argument("--seed", default="712")
    u.add_argument("--out", default="")
    u.add_argument("--bind-ip", default="0.0.0.0")
    u.add_argument("--smoke", action="store_true", help="도구 확인용(측정 아님). 남은 메모리 조건을 낮춘다")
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
    {"up": cmd_up, "scenario": cmd_scenario, "collect": cmd_collect, "down": cmd_down, "night": cmd_night}[a.cmd](a)


if __name__ == "__main__":
    main()

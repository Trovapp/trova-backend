"""윈도우 안에서 도구가 도는지 아주 낮은 부하로 본다(#700, 측정 아님). k6는 도커(grafana/k6:2.2.0)로 앱 포트 18080에 붙는다.

  python smoke.py [--only home,bookmarks] [--rate 1] [--duration-s 4]

기능마다 features.js solo를 한 번 돌리고 analyze_features.py case로 줄인 뒤 API별 상태 코드를 찍는다. 결과는 서버 결과 폴더의 smoke/.
토큰은 k6가 T89와 같은 격리 시험 전용 값(make_tokens.py)으로 만든다. 값은 환경 변수로만 넘기고 출력하지 않는다.
"""
import argparse
import json
import os
import subprocess
import sys
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import server_all  # noqa: E402

K6 = "grafana/k6:2.2.0"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--only", default="")
    p.add_argument("--rate", type=float, default=1)
    p.add_argument("--duration-s", type=int, default=4)
    p.add_argument("--extra", default="", help="admin_once·withdraw 같은 한 번짜리도 돌릴 때 쉼표로")
    p.add_argument("--analysis-n", type=int, default=0, help="0보다 크면 기능 대신 영상 분석 n개 동시(MODE=analysis)만 돈다")
    a = p.parse_args()
    out = Path(server_all.load()["out"]) / "smoke" / datetime.now().strftime("%H%M%S")
    out.mkdir(parents=True, exist_ok=True)
    cat = json.loads((HERE / "catalog.json").read_text(encoding="utf-8"))
    feats = [f["name"] for f in cat["features"] if f["name"] not in ("withdraw", "auth_exchange")]
    feats += ["auth_exchange"]
    if a.only:
        feats = a.only.split(",")
    if a.analysis_n > 0:
        feats = ["analysis"]
    env = dict(os.environ, TEST_JWT_SECRET=server_all.test_jwt_secret())
    for f in feats:
        label = f"smoke-{f}"
        mode_args = ["-e", "MODE=solo", "-e", f"FEATURE={f}", "-e", f"RATE={a.rate:g}", "-e", f"DURATION_S={a.duration_s}"]
        case_args = ["--mode", "solo", "--feature", f, "--rate", str(a.rate), "--duration-s", str(a.duration_s)]
        if a.analysis_n > 0:
            label = f"smoke-analysis-{a.analysis_n}"
            mode_args = ["-e", "MODE=analysis", "-e", f"N={a.analysis_n}"]
            case_args = ["--mode", "analysis", "--n", str(a.analysis_n)]
        cmd = ["docker", "run", "--rm", "--add-host", "host.docker.internal:host-gateway", "-e", "TEST_JWT_SECRET",
               "-v", f"{server_all.h.posix(HERE)}:/t:ro", "-v", f"{server_all.h.posix(out)}:/out", K6, "run", "--quiet",
               "--out", f"json=/out/points-{label}.json", "-e", "BASE=http://host.docker.internal:18080", "-e", f"LABEL={label}",
               *mode_args, "/t/features.js"]
        r = subprocess.run(cmd, env=env, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=900)
        (out / f"k6-{label}.log").write_text((r.stdout or "") + (r.stderr or ""), encoding="utf-8")
        if not (out / f"points-{label}.json").exists():
            print(f"{label}: k6 실패 {r.returncode} {(r.stderr or '')[-400:]}")
            continue
        subprocess.run([sys.executable, str(HERE / "analyze_features.py"), "case", "--points", str(out / f"points-{label}.json"),
                        "--label", label, *case_args, "--out-dir", str(out)], check=False)
    for line in (out / "cases.jsonl").read_text(encoding="utf-8").splitlines():
        c = json.loads(line)
        for k, v in sorted(c["by_api"].items()):
            print(f"  {c['label']:24s} {k:70s} {json.dumps(v['codes'])} p95 {v['p95']}")
    print(f"결과: {out}")


if __name__ == "__main__":
    main()

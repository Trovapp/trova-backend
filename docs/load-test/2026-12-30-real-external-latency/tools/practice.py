"""연습 실행(#712, 측정 아님). Windows 한 대에서 도구가 끝까지 도는지 본다. 결과 숫자는 쓰지 않는다.

  python server_real.py up --mode real --smoke --out <연습 폴더>/server/s3/server
  python practice.py --root <연습 폴더>
  (전후 JAR 연습: up --mode real --jar before --smoke --out <연습 폴더>/server/before-1/server, practice.py --root <연습 폴더> --bundle before-1)
  (다른 창에서 server_real.py sampler를 켜 두면 서버 표본도 본다)
  python server_real.py down
  python analyze_real.py --mac <연습 폴더>/mac --server <연습 폴더>/server --out <연습 폴더>/summary.md

하는 일: 시작 신호(signal_start.py) → 짧은 시각표(0~30초 실제 분포, 30~60초 Gemini·Google 30% 실패, 60초~ 실제 분포)
→ k6 도커로 mix_seeded.js 사용자 10명 90초 + 영상 분석 2개(5초 뒤) → 요청 CSV로 줄이기 → 가짜 서버·시험 DB 기록 거두기.
k6는 지난 smoke.py처럼 도커(grafana/k6:2.2.0)로 앱 포트 18080에 붙는다. 토큰 값은 환경 변수로만 넘기고 출력하지 않는다.
"""
import argparse
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
import server_real as sr  # noqa: E402

K6 = "grafana/k6:2.2.0"
SHORT = [{"at_s": 0, "name": "before", "overlay": {}},
         {"at_s": 30, "name": "fail30-gemini-google", "overlay": {"fail": {"gemini": 0.3, "google": 0.3}}},
         {"at_s": 60, "name": "after", "overlay": {}}]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", required=True)
    ap.add_argument("--base", default="http://127.0.0.1:18080")
    ap.add_argument("--bundle", default="s3", help="맥 결과 폴더 이름. s2·s3면 짧은 시각표를 넣고, 아니면(before-1 등) 넣지 않는다")
    ap.add_argument("--stages", default="10:90")
    a = ap.parse_args()
    mac = Path(a.root) / "mac" / a.bundle
    mac.mkdir(parents=True, exist_ok=True)
    r = subprocess.run([sys.executable, str(HERE / "signal_start.py"), "--base", a.base, "--bundle", "check"],
                       capture_output=True, text=True)
    (mac / "start-signal.txt").write_text(r.stdout.strip() + "\n", encoding="utf-8")
    print("시작 신호:", r.stdout.strip())
    if a.bundle in ("s2", "s3"):
        got = sr.mock("/__scenario", {"phases": SHORT})
        print("짧은 시각표 t0", round(got["t0"], 1))
    env = dict(os.environ, TEST_JWT_SECRET=sr.sa.test_jwt_secret())
    lt_root = HERE.parents[1]
    label = f"{a.bundle}-practice"
    cmd = ["docker", "run", "--rm", "--add-host", "host.docker.internal:host-gateway", "-e", "TEST_JWT_SECRET",
           "-v", f"{sr.sa.h.posix(lt_root)}:/lt:ro", "-v", f"{sr.sa.h.posix(mac)}:/out", "-w", "/lt/2026-12-30-real-external-latency/tools",
           K6, "run", "--quiet", "--out", f"json=/out/points-{label}.json", "-e", "BASE=http://host.docker.internal:18080",
           "-e", f"LABEL={label}", "-e", "SEED=712", "-e", "MODE=mix", "-e", f"STAGES={a.stages}", "-e", "ANALYSIS_N=2", "-e", "ANALYSIS_AT_S=5",
           "mix_seeded.js"]
    k = subprocess.run(cmd, env=env, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=1200)
    (mac / f"k6-{label}.log").write_text((k.stdout or "") + (k.stderr or ""), encoding="utf-8")
    print("k6 종료", k.returncode, (k.stdout or "").strip()[-300:])
    subprocess.run([sys.executable, str(sr.ALL / "analyze_features.py"), "case", "--points", str(mac / f"points-{label}.json"),
                    "--label", label, "--mode", "mix", "--out-dir", str(mac)], check=False)
    sr.cmd_collect()


if __name__ == "__main__":
    sys.path.insert(0, str(HERE))
    main()

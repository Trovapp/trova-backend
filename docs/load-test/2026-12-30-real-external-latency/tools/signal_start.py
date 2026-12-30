"""맥이 k6를 시작하기 직전에 시작 신호를 보낸다(#712). 지난 시험 night_signal.py(고치지 않음)의 call을 그대로 쓴다.
신호는 신호 전용 지어낸 사용자 750의 찜 폴더 't7s-<묶음>'이다. Windows(server_real.py night)가 2초마다 보고 그때부터
가짜 서버에 시각표(S2 느려짐, S3 실패)를 넣는다. 앱 포트만 쓴다. 토큰과 값을 출력하지 않는다.

  python3 signal_start.py --base B --bundle s2
"""
import argparse
import sys
import time
import urllib.error
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "2026-12-30-all-features" / "tools"))
import night_signal  # noqa: E402  지난 시험 도구(고치지 않음)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--base", required=True)
    p.add_argument("--bundle", required=True)
    a = p.parse_args()
    try:
        night_signal.call(a.base, "POST", "/api/bookmarks/folders", {"name": "t7s-" + a.bundle, "color": "#000000"})
        print("ok %d" % int(time.time()))
    except (urllib.error.URLError, OSError, ValueError) as e:
        print("fail " + type(e).__name__)
        sys.exit(1)


if __name__ == "__main__":
    main()

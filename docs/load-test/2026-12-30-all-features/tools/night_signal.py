"""밤 연속 실행(#700)에서 맥과 Windows가 앱 포트(18080)만으로 신호를 주고받는다. 새 포트·방화벽 변경 없음. 표준 라이브러리만(맥 python3).

신호는 신호 전용 지어낸 사용자 750의 찜 폴더 이름이다(다른 시험 블록이 쓰지 않는 사용자).
  준비됨: Windows(server_all.py night)가 묶음 서버를 새로 띄운 뒤 DB에 폴더 't7r-<묶음>'을 넣는다.
  끝남:   맥이 묶음을 마친 뒤 API로 폴더 't7d-<묶음>'을 만든다. Windows가 DB에서 보고 서버를 내린다.

  python3 night_signal.py wait --base B --bundles s1,solo-a,... --current s1 [--timeout-s 1800]
      준비 폴더를 기다려 그 묶음 이름을 찍는다(현재 묶음보다 뒤 묶음이 준비됐으면 그 이름을 찍어 맥이 건너뛰게 한다). 시간 초과면 빈 줄, 종료 코드 1.
  python3 night_signal.py done --base B --bundle s1

토큰은 T89·T16과 같은 격리 시험 전용 값(make_tokens.py, 운영 값 아님)으로 그때 만든다. 토큰과 값을 출력하지 않는다.
"""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "2026-12-split-machine" / "reproduce"))
import make_tokens  # noqa: E402  T89 도구(고치지 않음)

SIGNAL_USER = 750


def call(base, method, path, body=None):
    tok = make_tokens.token(SIGNAL_USER, int(time.time()), 1)
    req = urllib.request.Request(base + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Authorization": "Bearer " + tok, "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read() or b"null")


def folders(base):
    try:
        rows = call(base, "GET", "/api/bookmarks/folders") or []
    except (urllib.error.URLError, OSError, ValueError):
        return []
    return [x.get("name", "") for x in rows if isinstance(x, dict)]


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    w = sub.add_parser("wait")
    w.add_argument("--base", required=True)
    w.add_argument("--bundles", required=True)
    w.add_argument("--current", required=True)
    w.add_argument("--timeout-s", type=int, default=1800)
    d = sub.add_parser("done")
    d.add_argument("--base", required=True)
    d.add_argument("--bundle", required=True)
    a = p.parse_args()
    if a.cmd == "done":
        try:
            call(a.base, "POST", "/api/bookmarks/folders", {"name": "t7d-" + a.bundle, "color": "#000000"})
            print("ok")
        except (urllib.error.URLError, OSError, ValueError) as e:
            print("fail " + type(e).__name__)
            sys.exit(1)
        return
    order = a.bundles.split(",")
    later = order[order.index(a.current):]
    end = time.time() + a.timeout_s
    while time.time() < end:
        names = folders(a.base)
        ready = [b for b in later if "t7r-" + b in names and "t7d-" + b not in names]
        if ready:
            print(ready[0])
            return
        time.sleep(15)
    print("")
    sys.exit(1)


if __name__ == "__main__":
    main()

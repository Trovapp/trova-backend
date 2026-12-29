"""S2·S3 서버 쪽 확인(#703, 표준 라이브러리만). 윈도우에서 127.0.0.1로 동시에 N건을 보내 받은 503의 Retry-After를 센다.
전후 비교 숫자로 쓰지 않는다. 토큰은 시험 앱 전용(make_tokens.py, 운영 값 아님).

  python burst_headers.py --tokens <tokens.json> --label s2-local [--n 300] [--base http://127.0.0.1:18080]
"""
import argparse
import json
import threading
import urllib.error
import urllib.request
from collections import Counter


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--tokens", required=True)
    p.add_argument("--label", required=True)
    p.add_argument("--n", type=int, default=300)
    p.add_argument("--base", default="http://127.0.0.1:18080")
    a = p.parse_args()
    rows = json.load(open(a.tokens, encoding="utf-8"))
    gate = threading.Barrier(a.n)
    out = [None] * a.n

    def one(i):
        req = urllib.request.Request("%s/api/notifications?t=%s&i=%d&a=1" % (a.base, a.label, i),
                                     headers={"Authorization": "Bearer " + rows[i % (len(rows) - 1)]["token"]})
        gate.wait()
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                out[i] = (r.status, r.headers.get("Retry-After"))
        except urllib.error.HTTPError as e:
            out[i] = (e.code, e.headers.get("Retry-After"))
        except Exception as e:  # noqa: BLE001
            out[i] = (type(e).__name__, None)

    ts = [threading.Thread(target=one, args=(i,)) for i in range(a.n)]
    for t in ts:
        t.start()
    for t in ts:
        t.join()
    status = Counter(str(s) for s, _ in out)
    ra = Counter(v for s, v in out if s == 503)
    print(json.dumps({"label": a.label, "n": a.n, "status": dict(status),
                      "retry_after_503": dict(sorted(ra.items(), key=lambda kv: (kv[0] is None, int(kv[0]) if kv[0] and kv[0].isdigit() else 0)))},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()

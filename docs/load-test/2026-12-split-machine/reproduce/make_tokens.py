"""시험 앱 전용 JWT를 만든다(맥·Windows 어디서나, 표준 라이브러리만). seed.sql과 같은 규칙(사용자 n의 여행 id = n)이라
DB를 읽지 않고도 T91 flow.js가 읽는 모양([{token, tripId, userId}])으로 쓴다.
비밀값은 compose.yml의 격리용 JWT_SECRET이며 운영 값이 아니다. 그래도 토큰 파일은 레포 밖에 600으로 둔다.

사용: python3 make_tokens.py --users 300 --out <레포 밖 경로>/tokens.json [--hours 12]
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import time

SECRET = b"isolated-t89-split-secret-never-production-123456789"


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def token(user_id, now, hours):
    head = b64(b'{"alg":"HS256","typ":"JWT"}')
    body = b64(json.dumps({"sub": str(user_id), "iat": now, "exp": now + hours * 3600}).encode())
    signing = f"{head}.{body}"
    return signing + "." + b64(hmac.new(SECRET, signing.encode(), hashlib.sha256).digest())


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--users", type=int, default=300)
    p.add_argument("--out", required=True)
    p.add_argument("--hours", type=int, default=12)
    a = p.parse_args()
    now = int(time.time())
    rows = [{"userId": n, "tripId": n, "token": token(n, now, a.hours)} for n in range(1, a.users + 1)]
    with open(a.out, "w") as f:
        json.dump(rows, f)
    try:
        os.chmod(a.out, 0o600)
    except OSError:
        pass
    print(f"tokens {len(rows)} saved")

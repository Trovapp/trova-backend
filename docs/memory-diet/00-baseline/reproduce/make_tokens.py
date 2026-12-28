"""복제 앱 전용 JWT 300개(사용자 1~300)를 만든다. 비밀값은 compose.yml의 격리용 JWT_SECRET이며 운영 값이 아니다.

사용: python3 make_tokens.py <출력 tokens.json 경로>
"""
import base64
import hashlib
import hmac
import json
import os
import sys
import time

SECRET = b"isolated-memdiet-587-secret-never-production-1234567"


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def token(user_id, now):
    head = b64(b'{"alg":"HS256","typ":"JWT"}')
    body = b64(json.dumps({"sub": str(user_id), "iat": now, "exp": now + 6 * 3600}).encode())
    signing = f"{head}.{body}"
    return signing + "." + b64(hmac.new(SECRET, signing.encode(), hashlib.sha256).digest())


if __name__ == "__main__":
    out = sys.argv[1]
    now = int(time.time())
    with open(out, "w") as f:
        json.dump([token(n, now) for n in range(1, 301)], f)
    os.chmod(out, 0o600)
    print("토큰 300개 저장")

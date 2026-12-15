"""T89 재현 도구의 순수 함수 확인(Docker 없이). 실행: python -m unittest test_reproduce (이 폴더에서)."""
import base64
import hashlib
import hmac
import json
import unittest

import egress_gate
import make_tokens
import sampler


class GateTest(unittest.TestCase):
    def setUp(self):
        egress_gate.LEDGER.update({"gemini": 0, "google": 0, "kakao": 0, "gemini_stopped_at": None})
        self.caps = (egress_gate.GOOGLE_CAP, egress_gate.KAKAO_CAP, egress_gate.GEMINI_CAP)

    def tearDown(self):
        egress_gate.GOOGLE_CAP, egress_gate.KAKAO_CAP, egress_gate.GEMINI_CAP = self.caps

    def test_구글은_상한까지만_보낸다(self):
        egress_gate.GOOGLE_CAP = 2
        self.assertIsNone(egress_gate.decide("google"))
        self.assertIsNone(egress_gate.decide("google"))
        self.assertEqual(egress_gate.decide("google"), "google cap")
        self.assertEqual(egress_gate.LEDGER["google"], 2)

    def test_구글_상한_0이면_한_건도_안_보낸다(self):
        egress_gate.GOOGLE_CAP = 0
        self.assertEqual(egress_gate.decide("google"), "google cap")

    def test_제미나이_429_정지_뒤에는_거절한다(self):
        egress_gate.GEMINI_CAP = 0
        self.assertIsNone(egress_gate.decide("gemini"))
        egress_gate.LEDGER["gemini_stopped_at"] = "2026-12-15T20:00:00+0900"
        self.assertEqual(egress_gate.decide("gemini"), "gemini stopped after 429")

    def test_모르는_이름은_종류가_없다(self):
        self.assertIsNone(egress_gate.kind_of("www.youtube.com"))
        self.assertEqual(egress_gate.kind_of("maps.googleapis.com"), "google")


class TokenTest(unittest.TestCase):
    def test_토큰은_격리용_비밀값으로_서명된다(self):
        t = make_tokens.token(7, 1000, 1)
        head, body, sig = t.split(".")
        want = base64.urlsafe_b64encode(hmac.new(make_tokens.SECRET, f"{head}.{body}".encode(), hashlib.sha256).digest())
        self.assertEqual(sig, want.rstrip(b"=").decode())
        claims = json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))
        self.assertEqual(claims, {"sub": "7", "iat": 1000, "exp": 4600})

    def test_compose의_JWT_비밀값과_같다(self):
        with open("compose.yml", encoding="utf-8") as f:
            self.assertIn("JWT_SECRET: " + make_tokens.SECRET.decode(), f.read())


class SamplerTest(unittest.TestCase):
    def test_queryid는_숫자만_넣는다(self):
        sql = sampler.query_text_sql(["123", "-45", "1; drop table x"])
        self.assertIn("in (123,-45)", sql)
        self.assertNotIn("drop", sql)

    def test_queryid가_없으면_null(self):
        self.assertIn("in (null)", sampler.query_text_sql([]))


if __name__ == "__main__":
    unittest.main()

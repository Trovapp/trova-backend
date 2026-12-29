"""analyze.py 판정 로직 단위 테스트(#702). 표준 라이브러리만: python -m unittest test_analyze (split 폴더에서)."""
import os
import tempfile
import time
import unittest
from datetime import datetime
from pathlib import Path

import analyze as A


def firsts_with_lag(lags):
    return [{"i": k, "sent": k, "lag": x, "att": 1} for k, x in enumerate(lags)]


class 발생기_판정(unittest.TestCase):
    def test_일정한_차이는_빼고_흔들림만_본다(self):
        g = A.generator_check(firsts_with_lag([30.0] * 100), 0, 100)
        self.assertTrue(g["valid"])
        self.assertEqual(g["lag_p99_ms"], 0.0)

    def test_흔들림_p99가_10ms를_넘으면_뺀다(self):
        g = A.generator_check(firsts_with_lag([0.0] * 90 + [50.0] * 10), 0, 100)
        self.assertFalse(g["valid"])

    def test_빠진_반복이나_보낸_수가_다르면_뺀다(self):
        self.assertFalse(A.generator_check(firsts_with_lag([0.0] * 100), 3, 100)["valid"])
        self.assertFalse(A.generator_check(firsts_with_lag([0.0] * 99), 0, 100)["valid"])


class 다시_시도_모양(unittest.TestCase):
    """#703: 서버 Retry-After를 지킨 다시 시도의 분포·재거절·같은 초 무리."""

    def test_Retry_After_분포와_재거절_비율과_창_최대를_낸다(self):
        rej = [{"ra": 5, "st": 503}, {"ra": 5, "st": 503}, {"ra": 10, "st": 503}, {"ra": None, "st": 503}]
        retries = [{"sent": 5000, "st": 200}, {"sent": 5050, "st": 503}, {"sent": 5990, "st": 200}, {"sent": 10000, "st": 200}]
        out = A.retry_shape(rej, retries)
        self.assertEqual(out["first_503_retry_after"], {"5": 2, "10": 1, "none": 1})
        self.assertEqual(out["retry_rereject_pct"], 25.0)
        self.assertEqual(out["retry_peak_1s"], 3)          # 5000·5050·5990이 같은 5초 칸
        self.assertEqual(out["retry_peak_slide_1s"], 3)
        self.assertEqual(out["retry_peak_slide_100ms"], 2)  # 5000·5050

    def test_다시_보낸_것이_없으면_비율은_없다(self):
        out = A.retry_shape([], [])
        self.assertIsNone(out["retry_rereject_pct"])
        self.assertEqual(out["retry_peak_slide_1s"], 0)


class 스트레스_발생기_판정(unittest.TestCase):
    RATES = [80, 120]
    HOLD = 10

    def perfect(self, delay=lambda i: 0.0):
        n = int(A.stress_expected_count(self.RATES, self.HOLD))
        return [{"i": i, "sent": int(round(A.stress_scheduled_ms(i, self.RATES, self.HOLD) + 40 + delay(i))), "att": 1}
                for i in range(n)]

    def test_평평한_구간은_i_더하기_1을_속도로_나눈_시각이다(self):
        self.assertAlmostEqual(A.stress_scheduled_ms(0, [100], 10), 10.0)
        self.assertAlmostEqual(A.stress_scheduled_ms(99, [100], 10), 1000.0)

    def test_오르는_구간은_누적_수가_사다리꼴_넓이와_맞는다(self):
        # 80으로 11초(880건) 뒤 1초 동안 80 → 120: 그 1초에 100건. 누적 980건째(i = 979)는 오르기 끝(12초).
        self.assertAlmostEqual(A.stress_scheduled_ms(979, self.RATES, self.HOLD), 12000.0, places=6)

    def test_예정대로_보내면_정상이다(self):
        g = A.stress_generator_check(self.perfect(), 0, self.RATES, self.HOLD)
        self.assertTrue(g["valid"], g["reasons"])

    def test_뒤로_갈수록_밀리면_뺀다(self):
        rows = self.perfect(delay=lambda i: max(0, i - 1500) * 0.5)
        g = A.stress_generator_check(rows, 0, self.RATES, self.HOLD)
        self.assertFalse(g["valid"])
        self.assertTrue(any("흔들림" in r for r in g["reasons"]))

    def test_보낸_수가_구간_수보다_많이_모자라면_뺀다(self):
        rows = self.perfect()
        ok = A.stress_generator_check(rows[:-4], 0, self.RATES, self.HOLD)
        self.assertTrue(ok["valid"], ok["reasons"])  # 4구간이라 4건까지는 k6 경계 버림
        bad = A.stress_generator_check(rows[:-5], 0, self.RATES, self.HOLD)
        self.assertFalse(bad["valid"])

    def test_빠진_반복이_있으면_뺀다(self):
        self.assertFalse(A.stress_generator_check(self.perfect(), 7, self.RATES, self.HOLD)["valid"])


class 늦은_요청_세기(unittest.TestCase):
    def test_서버_늦음이_800ms_이상이면_늦은_요청이고_연결_중과_연결_뒤를_가른다(self):
        client = [{"i": 0, "att": 1, "ts": 1000, "conn": 0.3},
                  {"i": 1, "att": 1, "ts": 1000, "conn": 1003.0},   # SYN이 버려져 연결 맺기에 1초
                  {"i": 2, "att": 1, "ts": 1000, "conn": 0.4},      # 연결은 제때, 서버가 1초 뒤에 읽음
                  {"i": 3, "att": 1, "ts": 1000, "conn": 0.2},
                  {"i": 4, "att": 2, "ts": 9000, "conn": 0.2}]      # 다시 시도는 세지 않음
        server = [{"i": 0, "att": 1, "begin": 1005}, {"i": 1, "att": 1, "begin": 2010}, {"i": 2, "att": 1, "begin": 2050},
                  {"i": 3, "att": 1, "begin": 1799}]
        r = A.late_requests(client, server)
        self.assertEqual((r["matched"], r["late"], r["late_in_connect"], r["late_after_connect"]), (4, 2, 1, 1))
        self.assertEqual((r["late_delay_min_ms"], r["late_delay_max_ms"]), (1010, 1050))

    def test_서버_기록이_없는_요청은_따로_센다(self):
        r = A.late_requests([{"i": 0, "att": 1, "ts": 0, "conn": 0}], [])
        self.assertEqual((r["matched"], r["unmatched"], r["late"]), (0, 1, 0))

    def test_연결_시간을_더한_걸린_시간은_예전_원본이면_비운다(self):
        self.assertEqual(A.total_ms({"dur": 40, "conn": 1000.0, "blk": 2.0}), 1042.0)
        self.assertIsNone(A.total_ms({"dur": 40}))


def rnd(acc, late, overflow, sc="S2"):
    return {"accept_count": acc, "scenario": sc, "late": late, "overflows": overflow}


class 넘침_관계_판정(unittest.TestCase):
    def test_늦은_회차와_넘친_회차가_같고_큰_대기열은_둘_다_0이면_맞음(self):
        rounds = [rnd(100, 48, 120), rnd(100, 0, 0), rnd(100, 30, 30), rnd(1024, 0, 0), rnd(1024, 0, 0), rnd(100, 0, 0, "S1")]
        self.assertEqual(A.overflow_relation(rounds)["verdict"], "맞음")

    def test_늦었는데_넘침이_0인_회차가_있으면_틀림(self):
        self.assertEqual(A.overflow_relation([rnd(100, 48, 0), rnd(1024, 0, 0)])["verdict"], "틀림")

    def test_큰_대기열에서_늦으면_틀림(self):
        self.assertEqual(A.overflow_relation([rnd(100, 48, 60), rnd(1024, 5, 9)])["verdict"], "틀림")

    def test_기본_대기열에서_한_번도_안_늦으면_가리지_못함(self):
        self.assertEqual(A.overflow_relation([rnd(100, 0, 0), rnd(1024, 0, 0)])["verdict"], "가리지 못함")

    def test_넘침_수가_늦은_수보다_적거나_넘쳤는데_안_늦으면_일부_맞음(self):
        self.assertEqual(A.overflow_relation([rnd(100, 48, 20), rnd(1024, 0, 0)])["verdict"], "일부 맞음")
        self.assertEqual(A.overflow_relation([rnd(100, 48, 60), rnd(100, 0, 3), rnd(1024, 0, 0)])["verdict"], "일부 맞음")


class 겹침_판정(unittest.TestCase):
    def test_측정_밖_프로세스가_한_코어의_절반을_넘으면_겹침(self):
        t = time.mktime(datetime(2026, 12, 29, 20, 0, 5).timetuple())
        with tempfile.TemporaryDirectory() as d:
            p = Path(d, "win-procs.log")
            p.write_text("20:00:10 10.0s vmmemWSL:10:80.0 python*:11:9.0 java:12:6.0 기타:13:2.0\n"
                         "20:05:00 10.0s java:12:9.0\n", encoding="utf-8")
            hits = A.win_overlap(p, t, t + 3, own_pids={11})
        self.assertEqual(len(hits), 1)
        self.assertIn("java:12", hits[0])


class 네트워크_카운터(unittest.TestCase):
    def test_netstat_머리줄과_값줄을_짝지어_읽는다(self):
        import run_local
        text = ("TcpExt: SyncookiesSent ListenOverflows ListenDrops\nTcpExt: 0 7 9\n"
                "Tcp: RtoAlgorithm RetransSegs\nTcp: 1 12\n")
        c = run_local.parse_netstat(text)
        self.assertEqual((c["TcpExt.ListenOverflows"], c["TcpExt.ListenDrops"], c["Tcp.RetransSegs"]), (7, 9, 12))
        self.assertEqual(run_local.diff_counters({"a": 1, "b": 2}, {"a": 4, "b": 2}), {"a": 3})


if __name__ == "__main__":
    os.chdir(Path(__file__).parent)
    unittest.main()

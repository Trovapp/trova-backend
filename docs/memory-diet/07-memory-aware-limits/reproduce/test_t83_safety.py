"""T83 안전장치 단위 시험(도커·네트워크 없이). 사용: python -m unittest test_t83_safety  (이 폴더에서)"""
import json
import os
import sys
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import egress_gate as gate  # noqa: E402
import t83_safety as safety  # noqa: E402

HERE = Path(__file__).resolve().parent


def kst_epoch(y, mo, d, h, mi):
    return datetime(y, mo, d, h, mi, tzinfo=safety.KST).timestamp()


class GateLedgerTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())

    def test_전체_상한은_환경_변수로_120을_넘길_수_없다(self):
        self.assertEqual(gate.clamp_global_cap("500"), 120)
        self.assertEqual(gate.clamp_global_cap("30"), 30)
        self.assertEqual(gate.clamp_global_cap("abc"), 0)
        self.assertEqual(gate.clamp_global_cap(-3), 0)

    def test_단계_몫_기본값은_0이라_기동_중_Gemini는_막힌다(self):
        ledger = gate.Ledger(self.dir, 120, 3000)
        self.assertEqual(ledger.decide("generativelanguage.googleapis.com", "java"), (False, "stage-allowance"))
        self.assertEqual(ledger.total["gemini_forwarded"], 0)
        self.assertEqual(ledger.total["gemini_blocked"], 1)

    def test_단계_몫까지만_보내고_넘으면_거절한다(self):
        ledger = gate.Ledger(self.dir, 120, 3000)
        ledger.set_stage("s1", 2)
        self.assertTrue(ledger.decide("generativelanguage.googleapis.com", "python")[0])
        self.assertTrue(ledger.decide("generativelanguage.googleapis.com", "python")[0])
        self.assertEqual(ledger.decide("generativelanguage.googleapis.com", "python"), (False, "stage-allowance"))
        self.assertEqual(ledger.snapshot()["stage"]["gemini_by_caller"], {"python": 2})

    def test_누적은_파일로_이어지고_전체_상한에서_멈춘다(self):
        ledger = gate.Ledger(self.dir, 3, 3000)
        ledger.set_stage("s1", 10)  # 남은 전체 몫(3)으로 잘린다
        self.assertEqual(ledger.snapshot()["stage"]["allowance"], 3)
        for _ in range(3):
            self.assertTrue(ledger.decide("generativelanguage.googleapis.com", "java")[0])
        again = gate.Ledger(self.dir, 3, 3000)  # 컨테이너를 새로 띄운 경우
        self.assertEqual(again.total["gemini_forwarded"], 3)
        again.set_stage("s2", 5)
        self.assertEqual(again.decide("generativelanguage.googleapis.com", "java"), (False, "global-cap"))
        self.assertEqual(json.loads((self.dir / "ledger.json").read_text())["gemini_forwarded"], 3)

    def test_Google은_보내지_않고_한_건이면_정지해_Gemini도_막는다(self):
        ledger = gate.Ledger(self.dir, 120, 3000)
        ledger.set_stage("s1", 10)
        self.assertEqual(ledger.decide("places.googleapis.com", "java"), (False, "google-blocked"))
        self.assertIn("Google", ledger.stopped)
        self.assertEqual(ledger.decide("generativelanguage.googleapis.com", "python"), (False, "stopped"))
        self.assertEqual(ledger.total["google_attempts"], 1)

    def test_카카오는_세고_보내며_모르는_이름은_막는다(self):
        ledger = gate.Ledger(self.dir, 120, 1)
        self.assertEqual(ledger.decide("dapi.kakao.com", "java"), (True, "kakao-ok"))
        self.assertEqual(ledger.decide("dapi.kakao.com", "java"), (False, "kakao-cap"))
        self.assertEqual(ledger.decide("example.com", "java"), (False, "unknown-host"))

    def test_호출_주체는_UA로_나눈다(self):
        self.assertEqual(gate.caller_of("Python-urllib/3.12"), "python")
        self.assertEqual(gate.caller_of("google-genai-sdk/1.0 gl-java/21"), "java")
        self.assertEqual(gate.caller_of(""), "other")


class SafetyTest(unittest.TestCase):
    @mock.patch.dict(os.environ, {"T83_WINDOW_OVERRIDE": ""})  # 실행 셸에 예외가 켜져 있어도 기본 창을 시험한다
    def test_한국_시간_창(self):
        self.assertFalse(safety.kst_window_ok(kst_epoch(2026, 12, 12, 0, 59), 60)[0])
        self.assertTrue(safety.kst_window_ok(kst_epoch(2026, 12, 12, 1, 0), 60)[0])
        self.assertTrue(safety.kst_window_ok(kst_epoch(2026, 12, 12, 6, 0), 3600)[0])
        self.assertFalse(safety.kst_window_ok(kst_epoch(2026, 12, 12, 6, 30), 3600)[0])  # 07:30에 끝남
        self.assertFalse(safety.kst_window_ok(kst_epoch(2026, 12, 12, 7, 0), 60)[0])
        self.assertFalse(safety.kst_window_ok(kst_epoch(2026, 12, 11, 23, 0), 60)[0])
        self.assertTrue(safety.past_window_end(kst_epoch(2026, 12, 12, 7, 1)))
        self.assertFalse(safety.past_window_end(kst_epoch(2026, 12, 12, 3, 0)))

    def test_시간_창_예외가_없으면_창_밖은_거절한다(self):
        noon = kst_epoch(2026, 12, 12, 12, 0)
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop(safety.WINDOW_OVERRIDE_ENV, None)
            self.assertFalse(safety.kst_window_ok(noon, 60)[0])
            self.assertTrue(safety.past_window_end(noon))
        with mock.patch.dict(os.environ, {safety.WINDOW_OVERRIDE_ENV: "   "}):
            self.assertFalse(safety.kst_window_ok(noon, 60)[0])  # 공백뿐이면 예외 아님
            self.assertTrue(safety.past_window_end(noon))
        self.assertFalse(safety.kst_window_ok(noon, 60, override="")[0])

    def test_시간_창_예외가_있으면_창_밖도_통과하고_사유를_돌려준다(self):
        noon = kst_epoch(2026, 12, 12, 12, 0)
        with mock.patch.dict(os.environ, {safety.WINDOW_OVERRIDE_ENV: " 사용자 승인: 이용자 적음 "}):
            ok, msg = safety.kst_window_ok(noon, 3600)
            self.assertTrue(ok)
            self.assertEqual(msg, "시간 창 예외: 사용자 승인: 이용자 적음")
            self.assertFalse(safety.past_window_end(noon))
            self.assertEqual(safety.window_override(), "사용자 승인: 이용자 적음")
        self.assertEqual(safety.kst_window_ok(noon, 60, override="낮 승인"), (True, "시간 창 예외: 낮 승인"))

    def test_비밀값_파일은_두_이름만_허용하고_값은_돌려주지_않는다(self):
        d = Path(tempfile.mkdtemp())
        good = d / "s.env"
        good.write_text("# 주석\nGEMINI_API_KEY=g-secret\nKAKAO_REST_API_KEY=k-secret\n")
        problems = safety.check_secrets_file(good, ("GEMINI_API_KEY", "KAKAO_REST_API_KEY"))
        self.assertEqual(problems, [])
        bad = d / "b.env"
        bad.write_text("GEMINI_API_KEY=\nGOOGLE_PLACES_API_KEY=real\n")
        problems = safety.check_secrets_file(bad, ("GEMINI_API_KEY", "KAKAO_REST_API_KEY"))
        self.assertEqual(len(problems), 3)
        self.assertFalse(any("real" in p for p in problems))
        self.assertTrue(safety.check_secrets_file(d / "없음.env", ("KAKAO_REST_API_KEY",)))

    def test_연기_시험용_파일에는_실제_Gemini_키가_없다(self):
        d = Path(tempfile.mkdtemp())
        src = d / "s.env"
        src.write_text("GEMINI_API_KEY=g-secret\nKAKAO_REST_API_KEY=k-secret\n")
        dst = d / "smoke.env"
        safety.write_kakao_only(src, dst)
        text = dst.read_text()
        self.assertNotIn("g-secret", text)
        self.assertIn("KAKAO_REST_API_KEY=k-secret", text)
        self.assertIn(f"GEMINI_API_KEY={safety.SMOKE_GEMINI_PLACEHOLDER}", text)

    def test_계획_몫과_승인_범위(self):
        limit = json.loads((HERE / "plans/limit.json").read_text(encoding="utf-8"))
        abba = json.loads((HERE / "plans/abba.json").read_text(encoding="utf-8"))
        smoke = json.loads((HERE / "plans/smoke.json").read_text(encoding="utf-8"))
        self.assertLessEqual(safety.plan_allowance(limit), gate.APPROVED_GEMINI_MAX)
        self.assertEqual(safety.plan_allowance(smoke), 0)
        self.assertEqual(safety.stage_allowance(abba, abba["stages"][0]), 2 * 5 + 2 * 2)
        self.assertFalse(safety.budget_check(13, 14)[0])
        self.assertTrue(safety.budget_check(14, 14)[0])

    def test_ABBA_2차는_남은_몫_32_안에서_기본_자리보다_많은_사진을_찾는다(self):
        abba2 = json.loads((HERE / "plans/abba2.json").read_text(encoding="utf-8"))
        stage = abba2["stages"][0]
        rounds = len(abba2["order"].split())
        # 1차 뒤 관문 누적 88/120 — 남은 32를 넘지 않는다.
        self.assertLessEqual(rounds * safety.stage_allowance(abba2, stage), 120 - 88)
        # 기본 자리(max-concurrent 2)보다 많아야 남은 메모리 기준(더 준 자리)이 쓰인다.
        self.assertGreater(stage["photos"], 2)
        # 사진 준비를 기다리는 상한이 단계 최소 시간 안에 끝난다(분석이 없으면 min_s에서 단계가 끝난다).
        self.assertLessEqual(stage["photo_start_s"] + stage["photo_ready_cap_s"], stage["min_s"])
        # 같은 JAR로 전/후를 나눈다: 남은 메모리 기준만 다르다.
        self.assertEqual(abba2["app_env_by_jar"]["before"], {"APP_HEAVY_PHOTO_MEMORY_AWARE": "false"})
        self.assertEqual(abba2["app_env_by_jar"]["after"], {"APP_HEAVY_PHOTO_MEMORY_AWARE": "true"})

    def test_우회_의심(self):
        self.assertFalse(safety.bypass_suspected(3, 5))
        self.assertTrue(safety.bypass_suspected(6, 5))

    def test_영상_목록은_40개_이하_공개_링크(self):
        urls = [u.strip() for u in (HERE / "urls.txt").read_text(encoding="utf-8").splitlines() if u.strip() and not u.startswith("#")]
        self.assertLessEqual(len(urls), 40)
        self.assertEqual(len(set(urls)), len(urls))
        self.assertTrue(all(u.startswith(("https://www.instagram.com/reel/", "https://www.youtube.com/shorts/")) for u in urls))


if __name__ == "__main__":
    unittest.main()

"""분석 뒤 오탐 거르기(ADR 0074)의 오프라인 추정 — T75 100개 실측의 수정 전 결과로 후보들을 비교한다.
Gemini·카카오는 부르지 않는다. 실행: python3 -m unittest discover -s eval/place-extract -p test_estimate_post_filter.py -v"""
import sys
import unittest
from pathlib import Path

import estimate_post_filter as est

FIXTURE = Path(__file__).resolve().parent / "experiments" / "2026-12-10-no-place-post-filter" / "before-t75.jsonl"
TARGETS = set(est.DEFAULT_TARGETS.split(","))


class EstimatePostFilterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.records = est.load_records(FIXTURE)

    def test_비교표를_출력한다(self):
        table = est.render_table(self.records, TARGETS)
        sys.stdout.reconfigure(encoding="utf-8")  # Windows 콘솔 기본(cp949)에서도 표가 깨지지 않게
        print("\n" + table)
        self.assertIn("고른 방법", table)

    def test_고른_방법은_14_92번을_고치고_해변_관광지_정답을_잃지_않는다(self):
        result = est.evaluate(self.records, est.rule_chosen, TARGETS)
        self.assertEqual(result["fixed"], ["14", "92"])
        self.assertEqual(result["lostTrue"], ["81:담양샌드"])  # 1차가 지역 이름만 낸 영상에서 2차가 찾은 가게(한계)
        lost_cases = {name.split(":")[0] for name in result["lostTrue"]}
        self.assertFalse(lost_cases & {"2", "6", "7", "9", "11", "12", "20", "24", "58", "61"})

    def test_근거_위치_방법은_한_가게_영상의_정답을_크게_잃는다(self):
        result = est.evaluate(self.records, est.rule_evidence_position, TARGETS)
        self.assertGreaterEqual(len(result["lostTrue"]), 15)


if __name__ == "__main__":
    unittest.main()

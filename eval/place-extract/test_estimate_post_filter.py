"""분석 뒤 오탐 거르기(ADR 0074)의 오프라인 추정 — T75 100개 실측의 수정 전 결과로 후보들을 비교한다.
Gemini·카카오는 부르지 않는다. 실행: python3 -m unittest discover -s eval/place-extract -p test_estimate_post_filter.py -v"""
import sys
import unittest
from pathlib import Path

import estimate_post_filter as est

EXPERIMENT = Path(__file__).resolve().parent / "experiments" / "2026-12-10-no-place-post-filter"
FIXTURE = EXPERIMENT / "before-t75.jsonl"
# PR #633에서 바로잡은 정답(test/eval-100-videos 659c1944의 eval/extraction/answers.csv 그대로).
ANSWERS = EXPERIMENT / "answers-659c1944.csv"
TARGETS = set(est.DEFAULT_TARGETS.split(","))


class EstimatePostFilterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.records = est.load_records(FIXTURE)
        cls.answers = est.load_answers(ANSWERS)

    def test_비교표를_출력한다(self):
        sys.stdout.reconfigure(encoding="utf-8")  # Windows 콘솔 기본(cp949)에서도 표가 깨지지 않게
        for answers in (self.answers, None):
            table = est.render_table(self.records, TARGETS, answers)
            print("\n" + table)
            self.assertIn("고른 방법", table)

    def test_정정된_정답에서_장소_없음은_9개이고_사용자_정답_영상은_장소가_있다(self):
        run = {est.case_number(r) for r in self.records}  # answers.csv는 100개 실측 밖 영상도 담는다
        no_place = sorted((no for no, a in self.answers.items()
                           if no in run and not a["names"] and not a["addressOnly"]), key=int)
        # 5·15·91은 수정 전에도 출력이 없었다(대상 6개는 출력이 있던 영상).
        self.assertEqual(no_place, ["5", "14", "15", "16", "25", "40", "65", "91", "92"])
        for no in ("71", "75", "77", "84", "85", "86"):
            self.assertTrue(self.answers[no]["names"], no)
        for no in ("56", "90", "95", "96", "98"):
            self.assertTrue(self.answers[no]["addressOnly"], no)

    def test_고른_방법은_14_92번을_고치고_해변_관광지_정답을_잃지_않는다(self):
        result = est.evaluate(self.records, est.rule_chosen, TARGETS)
        self.assertEqual(result["fixed"], ["14", "92"])
        self.assertEqual(result["lostTrue"], ["81:담양샌드"])  # 1차가 지역 이름만 낸 영상에서 2차가 찾은 가게(한계)
        lost_cases = {name.split(":")[0] for name in result["lostTrue"]}
        self.assertFalse(lost_cases & {"2", "6", "7", "9", "11", "12", "20", "24", "58", "61"})

    def test_정정된_정답으로는_장소_없음_9개_중_오탐_6개가_4개로_줄고_사용자_정답_영상은_지우지_않는다(self):
        base = est.evaluate(self.records, lambda record, output: output, TARGETS, self.answers)
        result = est.evaluate(self.records, est.rule_chosen, TARGETS, self.answers)
        self.assertEqual((base["noPlaceWithOutput"], base["noPlaceCases"]), (6, 9))
        self.assertEqual((result["noPlaceWithOutput"], result["noPlaceCases"]), (4, 9))
        self.assertEqual(result["lostTrue"], ["81:담양샌드"])
        self.assertEqual(result["addressOnlyRemoved"], [])  # 주소만 정답(56·90·95·96·98) 영상의 출력은 그대로

    def test_근거_얇은_영상_규칙이_지운_진짜_가게는_1차가_놓친_81번_하나다(self):
        thin = est.thin_evidence_removals(self.records, self.answers)
        self.assertEqual([r for r in thin["removed"] if r.endswith("(정답)")], ["81:담양샌드(정답)"])

    def test_근거_위치_방법은_한_가게_영상의_정답을_크게_잃는다(self):
        result = est.evaluate(self.records, est.rule_evidence_position, TARGETS)
        self.assertGreaterEqual(len(result["lostTrue"]), 15)


if __name__ == "__main__":
    unittest.main()

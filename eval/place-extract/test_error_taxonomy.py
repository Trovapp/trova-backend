"""error_taxonomy.py 회귀 검사(T82). 실행: python3 -m unittest test_error_taxonomy (eval/place-extract 폴더에서, API 호출 없음)."""
import unittest

import error_taxonomy as t


def rec(output, candidates=()):
    return {"output": output, "collectCandidates": list(candidates), "notPlace": False}


def types(no, record, expected):
    return sorted((e.kind, e.name, e.type) for e in t.classify({"r": {no: record}}, {no: expected})["r"])


class ScoringTest(unittest.TestCase):
    def test_기존_채점은_포함이면_맞고_strict는_완전히_같아야_맞다(self):
        self.assertEqual(t.legacy_scores(["대구서문시장"], ["서문시장"]), (1.0, 1.0))
        self.assertEqual(t.strict_scores(["대구서문시장"], ["서문시장"]), (0.0, 0.0))
        self.assertEqual(t.strict_scores(["소보로연구소"], ["소보로 연구소"]), (1.0, 1.0))

    def test_출력이_비면_정밀도는_1이다(self):
        self.assertEqual(t.legacy_scores([], ["울산역"]), (0.0, 1.0))


class ClassifyTest(unittest.TestCase):
    def test_지역_접두와_지점은_지점_유형이다(self):
        self.assertEqual(types("74", rec(["대구서문시장"]), ["서문시장"]), [("loose", "서문시장", t.BRANCH)])
        self.assertEqual(types("70", rec(["풍년제과"]), ["풍년제과 본점"]), [("loose", "풍년제과 본점", t.BRANCH)])

    def test_정답_일부만_내면_범위_유형이다(self):
        self.assertEqual(types("3", rec(["아트나인"]), ["아트나인&잇나인"]), [("loose", "아트나인&잇나인", t.SCOPE)])

    def test_어순만_다른_이름은_철자_유형이고_해운대역은_해운대바다뷰와_짝짓지_않는다(self):
        self.assertEqual(types("1", rec(["카페명월"]), ["명월카페"]), [("near", "명월카페", t.SPELL)])
        self.assertEqual(types("6", rec(["해운대바다뷰"]), ["해운대역"]),
                         [("fp", "해운대바다뷰", t.REGION), ("miss", "해운대역", t.TRANSIT)])

    def test_놓친_정답은_1차_후보에_있었는지로_나눈다(self):
        got = types("11", rec(["안목해변"], ["강릉", "소돌공원"]), ["안목해변", "소돌공원", "교동장칼국수"])
        self.assertEqual(got, [("miss", "교동장칼국수", t.MISS_NOCAND), ("miss", "소돌공원", t.MISS_CAND)])

    def test_후보가_정답보다_짧은_지역_이름이면_후보에_있었다고_보지_않는다(self):
        self.assertEqual(types("12", rec([], ["강릉"]), ["강릉사임당오징어순대"]),
                         [("miss", "강릉사임당오징어순대", t.MISS_NOCAND)])

    def test_정답_아닌_출력은_역이면_지역_유형_아니면_주변_장소다(self):
        self.assertEqual(types("3", rec(["사당역", "도쿄빙수"]), ["도쿄빙수"]), [("fp", "사당역", t.REGION)])
        self.assertEqual(types("83", rec(["바다김밥", "이순신광장"]), ["바다김밥"]), [("fp", "이순신광장", t.NEARBY)])

    def test_사람이_정한_짝과_유형을_쓴다(self):
        self.assertEqual(types("47", rec(["아든"]), ["여든여덟밤"]), [("near", "여든여덟밤", t.SPELL)])
        self.assertEqual(types("62", rec(["라망휘낭시에"]), ["울산역"]),
                         [("fp", "라망휘낭시에", t.AMBIG), ("miss", "울산역", t.TRANSIT)])

    def test_처리_실패와_장소_없음_오탐(self):
        self.assertEqual(types("89", {"output": None}, ["칠성암"]), [("fail", "칠성암", t.FAIL)])
        self.assertEqual(types("16", rec(["광안리"]), []), [("noplace_fp", "광안리", t.NOPLACE)])


class StabilityTest(unittest.TestCase):
    def test_같은_영상_같은_유형의_비슷한_이름끼리_일대일로_짝짓는다(self):
        expected = {"61": ["씨팝"]}
        runs = {"a": {"61": rec(["씨팝", "해운대시장", "해운대해수욕장"])}, "b": {"61": rec(["씨팝", "해운대시장"])}}
        errors = t.classify(runs, expected)
        stable = t.stability(errors)
        got = {e.name: s for e, s in zip(errors["a"], stable["a"])}
        self.assertEqual(got, {"해운대시장": True, "해운대해수욕장": False})
        self.assertEqual(stable["b"], [True])

    def test_유형이_다르면_같은_정답이라도_흔들림이다(self):
        errors = t.classify({"a": {"89": rec([])}, "b": {"89": {"output": None}}}, {"89": ["칠성암"]})
        self.assertEqual(t.stability(errors), {"a": [False], "b": [False]})


class UpperBoundTest(unittest.TestCase):
    def test_유형을_고치면_그만큼만_오르고_전부_고치면_1이다(self):
        expected = {"1": ["서문시장", "울산역"], "2": ["바다김밥"], "3": []}
        records = {"1": rec(["대구서문시장"]), "2": rec(["바다김밥", "이순신광장"]), "3": rec(["광안리"])}
        errors = t.classify({"r": records}, expected)["r"]
        base = t.means(records, expected, errors)
        self.assertEqual((base["recall"], base["strict_recall"], base["noplace_fp"]), (0.75, 0.5, 1))
        branch = t.means(records, expected, errors, {t.BRANCH})
        self.assertEqual((branch["recall"], branch["strict_recall"]), (0.75, 0.75))
        everything = t.means(records, expected, errors, set(t.TYPES))
        self.assertEqual([everything[k] for k in t.METRICS] + [everything["noplace_fp"]], [1.0, 1.0, 1.0, 1.0, 0])

    def test_처리_실패를_고치면_그_영상이_평균에_들어간다(self):
        expected = {"1": ["성심당"], "2": ["칠성암"]}
        records = {"1": rec(["성심당"]), "2": {"output": None}}
        errors = t.classify({"r": records}, expected)["r"]
        self.assertEqual(t.means(records, expected, errors)["videos"], 1)
        self.assertEqual(t.means(records, expected, errors, {t.FAIL})["videos"], 2)


if __name__ == "__main__":
    unittest.main()

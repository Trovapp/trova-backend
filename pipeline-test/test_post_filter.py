"""분석 뒤 오탐 거르기(ADR 0074) — 장소가 없는 영상에서 2차가 낸 지역 이름·1차 후보에 없던 이름을 코드로 뺀다.
예시는 T75 100개 실측(2026-12-10)의 수정 전 출력과 1차 후보 그대로다. Gemini는 부르지 않는다.
실행: python3 -m unittest test_post_filter (pipeline-test 폴더에서)."""
import contextlib
import io
import json
import unittest
from unittest import mock

import extract_places
from extract_places import drop_ungrounded_places, grounded_in_candidates, is_area_name


def place(name: str, category: str = "attraction", **extra) -> dict:
    return {"name": name, "nameCandidates": [name], "category": category, "address": None, **extra}


def names(places: list[dict]) -> list[str]:
    return [p["name"] for p in places]


class 오탐_패턴_Test(unittest.TestCase):
    """정답이 "장소 없음"인 영상의 수정 전 출력."""

    def test_16번_지역_해변_동네_이름만인_광안리_해운대는_뺀다(self):
        kept = drop_ungrounded_places(
            [place("광안리"), place("해운대"), place("렌데자뷰")], ["부산", "광안리", "해운대", "렌데자뷰"])
        # 렌데자뷰는 1차 후보에 있는 이름이라 남는다 — 이 방법의 한계(ADR 0074).
        self.assertEqual(names(kept), ["렌데자뷰"])

    def test_14번_1차_후보에_지역_업종을_덧붙인_이름은_뺀다(self):
        kept = drop_ungrounded_places([place("전주한옥마울카페", "cafe")], ["전주", "전주 한옥마을", "한옥마을"])
        self.assertEqual(kept, [])

    def test_14번_관광지_후보에_업종을_덧붙인_이름은_오타가_없어도_뺀다(self):
        # 모델 오타(한옥마울)에 기대지 않는다 — 한옥마을 안의 어느 카페인지 1차 후보에 근거가 없다.
        for name in ("전주한옥마을카페", "한옥마을 카페", "전주 한옥마을 카페"):
            with self.subTest(name=name):
                kept = drop_ungrounded_places([place(name, "cafe")], ["전주", "전주 한옥마을", "한옥마을"])
                self.assertEqual(kept, [])

    def test_14번_관광지_이름_그대로는_1차_후보에_있어_남는다_한계(self):
        # 전주한옥마을 자체는 1차 후보와 같은 이름이라 코드로는 오탐인지 가를 수 없다(16번 렌데자뷰와 같은 한계, ADR 0074).
        places = [place("전주한옥마을")]
        self.assertEqual(drop_ungrounded_places(places, ["전주", "전주 한옥마을", "한옥마을"]), places)

    def test_92번_1차_후보에_없던_이름은_뺀다(self):
        kept = drop_ungrounded_places([place("니모마을")], ["부산", "삿포로", "경기도"])
        self.assertEqual(kept, [])

    def test_25_40_65번_제목_해시태그에서_1차_후보로_온_이름은_남는다_한계(self):
        # 이름이 1차 후보에 그대로 있어 코드로는 진짜 가게 영상(79번 순고후문호떡 등)과 가를 수 없다(ADR 0074 표).
        cases = [
            ([place("해운대바다김밥", "restaurant")], ["부산", "해운대", "해운대 바다김밥"]),
            ([place("엔드투앤드", "cafe")], ["엔드투앤드"]),
            ([place("제주라프", "cafe")], ["제주", "제주동쪽여행코스", "제주라프"]),
        ]
        for places, candidates in cases:
            with self.subTest(name=places[0]["name"]):
                self.assertEqual(drop_ungrounded_places(places, candidates), places)


class 정답은_남는다_Test(unittest.TestCase):
    """해변·관광지 자체가 정답인 영상과 1차 후보를 2차가 다듬은 이름은 지우지 않는다."""

    def test_7번_해수욕장_10곳은_모두_남는다(self):
        beaches = ["삼양해수욕장", "함덕해수욕장", "김녕해수욕장", "세화해수욕장", "표선해수욕장", "중문색달해수욕장",
                   "화순금모래해변", "판포포구", "협재해수욕장", "이호테우해변"]
        places = [place(n) for n in beaches]
        self.assertEqual(drop_ungrounded_places(places, ["제주도", "제주특별자치도"] + beaches), places)

    def test_2번_해변_전망대_항구는_남는다(self):
        output = ["하평해변", "동쪽바다중앙시장", "어달항", "논골담길", "바람의언덕전망대", "도째비골해랑전망대"]
        candidates = ["KTX 청량리역", "묵호역", "하평해변", "동쪽바다중앙시장", "어달항", "논골담길",
                      "바람의언덕 전망대", "도째비골해랑전망대", "묵호"]
        places = [place(n) for n in output]
        self.assertEqual(drop_ungrounded_places(places, candidates), places)

    def test_58번_마을_해안_공원은_남는다(self):
        output = ["감지해변", "깡깡이예술마을", "흰여울문화마을", "75광장", "중리노을전망대", "청학수변공원"]
        places = [place(n) for n in output]
        self.assertEqual(drop_ungrounded_places(places, output + ["흰여울해안터널"]), places)

    def test_후보가_많은_영상에서_2차가_더한_곳은_지우지_않는다(self):
        # 11번: 1차가 놓친 여름의집을 2차가 찾았다(정답).
        candidates = ["강릉", "서울역", "강릉역", "순두부젤라또", "안목해변", "강릉중앙시장", "초당모꼬지", "소돌해변"]
        places = [place("안목해변"), place("여름의집", "lodging")]
        self.assertEqual(drop_ungrounded_places(places, candidates), places)

    def test_철자_보정_지역_지점_덧붙임은_1차_후보와_이어진다(self):
        for name, candidates in (
            ("트로페오비토리아", ["사당", "트롭페오비토리아"]),
            ("군산철길마을", ["군산 철길마을", "군산"]),
            ("수원만두영통매탄점", ["수원", "영통", "수원만두 영통매탄점"]),
            ("마리나베이커리", ["안산", "마리나베이커리"]),
            ("시소카이막", ["시소카이막", "제주"]),
            ("명월카페", ["김해", "명월"]),  # 관광지 이름이 아닌 상호 약칭에 업종을 붙인 것은 같은 가게
            ("순천고등학교후문호떡", ["순천", "순고후문호떡"]),  # 약칭 해시태그를 2차가 정식 이름으로 늘림
        ):
            with self.subTest(name=name):
                self.assertTrue(grounded_in_candidates(name, candidates))

    def test_대안_철자가_1차_후보와_이어지면_남는다(self):
        kept = drop_ungrounded_places(
            [{"name": "하늘길", "nameCandidates": ["하늘길", "하늘기"], "category": "attraction"}], ["남해", "하늘기"])
        self.assertEqual(names(kept), ["하늘길"])

    def test_주소가_적힌_장소나_가게_업종의_지역_이름은_남긴다(self):
        places = [place("니모마을", address="부산 영도구 어딘가로 1"), place("해운대", "restaurant")]
        self.assertEqual(drop_ungrounded_places(places, ["부산", "해운대", "삿포로"]), places)

    def test_1차_후보가_없으면_비교할_근거가_없어_그대로_둔다(self):
        places = [place("33떡볶이", "restaurant")]
        self.assertEqual(drop_ungrounded_places(places, []), places)


class 지역_이름_판정_Test(unittest.TestCase):
    def test_지역_동네_이름만이면_지역_이름이다(self):
        for name in ("광안리", "해운대", "부산 해운대구", "애월읍", "서귀포"):
            with self.subTest(name=name):
                self.assertTrue(is_area_name(name))

    def test_그_안의_해변_시장_포구는_지역_이름이_아니다(self):
        for name in ("해운대해수욕장", "광안리해변", "해운대시장", "판포포구", "김녕포구", "렌데자뷰", ""):
            with self.subTest(name=name):
                self.assertFalse(is_area_name(name))

    def test_2차_실패_때_대신_낼_1차_후보에서도_포구는_남긴다(self):
        self.assertEqual(names(extract_places.places_from_candidates(["제주", "판포포구"])), ["판포포구"])

    def test_포구로_끝나는_자치구는_계속_지역_이름이다(self):
        for name in ("마포구", "영등포구", "서울 마포구", "서울특별시 영등포구"):
            with self.subTest(name=name):
                self.assertTrue(is_area_name(name))

    def test_2차_실패_때_대신_낼_1차_후보에서_마포구는_뺀다(self):
        self.assertEqual(names(extract_places.places_from_candidates(["서울", "마포구", "연남동 카페X"])),
                         ["연남동 카페X"])

    def test_약칭이_아닌_다른_이름은_1차_후보와_이어지지_않는다(self):
        for name, candidates in (
            ("니모마을", ["부산", "삿포로", "경기도"]),
            ("순천만국가정원", ["순천", "순고후문호떡"]),
        ):
            with self.subTest(name=name):
                self.assertFalse(grounded_in_candidates(name, candidates))


class 파이프라인_연결_Test(unittest.TestCase):
    def _run(self, collect: dict, filter_result: list[dict], description: str = "제목: #순고후문호떡"):
        def fake(parts, model, api_key, operation, parse):
            if operation.endswith("collect"):
                return parse(json.dumps(collect, ensure_ascii=False))
            return filter_result

        with mock.patch.object(extract_places, "load_api_key", return_value="k"), \
                mock.patch.object(extract_places, "call_gemini_with_repair", side_effect=fake), \
                contextlib.redirect_stderr(io.StringIO()):
            return extract_places.extract_places(video_uri="https://youtu.be/x", post_description=description)

    def test_장소_영상_판정에서_모두_걸러지면_빈_결과로_끝난다(self):
        result = self._run({"isPlaceContent": True, "candidates": ["부산", "삿포로", "경기도"]},
                           [{"name": "니모마을", "category": "attraction", "confidence": 0.9}])
        self.assertEqual(result, [])

    def test_거르기에서_오류가_나면_원래_2차_출력으로_진행한다(self):
        with mock.patch.object(extract_places, "drop_ungrounded_places", side_effect=RuntimeError("boom")):
            result = self._run({"isPlaceContent": True, "candidates": ["부산", "삿포로", "경기도"]},
                               [{"name": "니모마을", "category": "attraction", "confidence": 0.9}])
        self.assertEqual(names(result), ["니모마을"])

    def test_장소_아님을_단서로_넘긴_경우는_1차_후보로_거르지_않는다(self):
        result = self._run({"isPlaceContent": False, "candidates": ["스파오"]},
                           [{"name": "순고후문호떡", "category": "restaurant", "confidence": 0.8}])
        self.assertEqual(names(result), ["순고후문호떡"])


if __name__ == "__main__":
    unittest.main()

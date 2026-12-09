"""정답이 '장소 안 나옴'인 영상에서 장소를 내던 오탐 줄이기(T75).
2차 실험(2026-12-09) 오탐 6개 중 이름을 댓글·DM으로 돌린 게시물(25·92)과 제목·해시태그의 지역 이름을 장소로 낸 것(14·16).
실행: python3 -m unittest test_no_place_false_positive (pipeline-test 폴더에서). Gemini는 부르지 않는다(가짜 응답)."""
import contextlib
import io
import json
import unittest
from unittest import mock

import extract_places

# 실제 게시물 설명(2026-12-09 yt-dlp로 읽은 공개 설명, 줄임 없음 또는 앞부분).
REEL_25 = "부산 여행 필수코스는 여깁니다!\n\n업체명 주소는! \n고정댓글 확인\n\n#부산여행 #해운대맛집 #부산맛집"
REEL_92 = (
    "여기 우리나라 맞죠,,,?🥹 부산 사람 감동시킨 눈 내리는 일본 감성 마을,,🏡❄️\n\n"
    "긍까🧣삿포로 아니고 우리나라 경기도,,✨\n\n📅 2026.12.12 ~ 2027.01.03\n"
    "======================\n💬 댓글에 [ㅈㅇ] 남겨주시면\n입장 금액부터 축제 정보까지\n"
    "싹 정리해서 보내드릴게요! 💌\n======================\n\n#서울근교여행 #경기도가볼만한곳 #겨울축제"
)


class WithheldNameCueTest(unittest.TestCase):
    def test_이름을_댓글이나_DM으로_돌린_설명을_알아본다(self):
        for text in (
            REEL_25,
            REEL_92,
            "장소는 고정 댓글에 있어요",
            "가게 위치는 프로필 링크 참고",
            "상호명은 DM 주세요",
        ):
            with self.subTest(text=text[:20]):
                self.assertTrue(extract_places.withholds_place_name(text))

    def test_이름이_적힌_설명이나_일반_댓글_부탁은_아니다(self):
        for text in (
            None,
            "",
            "제목: 35년 전통 레전드 호떡?! #순고후문호떡 #순천맛집",
            "📍해천어부 서울 종로구 돈화문로11다길 32",
            "구독 좋아요 댓글 부탁드려요! #부산여행",
            "제목: 전주 한옥마을 카페 추천 #전주 #전주한옥마을",
            "주소: 부산 해운대구 구남로 12 (댓글로 후기 남겨 주세요)",
        ):
            with self.subTest(text=text):
                self.assertFalse(extract_places.withholds_place_name(text))

    def test_이름을_돌린_게시물이면_두_호출_모두에_짐작하지_말라는_안내를_붙인다(self):
        parts = extract_places._build_parts(None, None, None, "P", post_description=REEL_25)
        joined = "\n".join(p["text"] for p in parts if "text" in p)
        self.assertIn(extract_places.WITHHELD_NAME_NOTE, joined)

    def test_이름이_적힌_게시물에는_안내를_붙이지_않는다(self):
        parts = extract_places._build_parts(None, None, None, "P", post_description="#순고후문호떡 #순천맛집")
        joined = "\n".join(p["text"] for p in parts if "text" in p)
        self.assertNotIn(extract_places.WITHHELD_NAME_NOTE, joined)


class WithheldNamePlacesTest(unittest.TestCase):
    def _run(self, candidates: list, filter_places: list, description: str | None):
        def fake(parts, model, api_key, operation, parse):
            if operation.endswith("collect"):
                return parse(json.dumps({"isPlaceContent": True, "candidates": candidates}, ensure_ascii=False))
            return [dict(p) for p in filter_places]

        with mock.patch.object(extract_places, "load_api_key", return_value="k"), \
                mock.patch.object(extract_places, "call_gemini_with_repair", side_effect=fake), \
                contextlib.redirect_stderr(io.StringIO()):
            return extract_places.extract_places(video_uri="https://youtu.be/x", post_description=description)

    def test_이름을_돌린_게시물에서_1차_후보에_없던_이름은_뺀다(self):
        # 92번: 1차 후보는 부산·삿포로·경기도뿐인데 2차가 풍경으로 짐작한 "니모마을"을 냈다.
        guessed = {"name": "니모마을", "nameCandidates": ["니모마을", "니니모리"], "category": "attraction",
                   "confidence": 0.7}
        result = self._run(["부산", "삿포로", "경기도"], [guessed], REEL_92)
        self.assertEqual(result, [])

    def test_이름을_돌린_게시물이어도_1차_후보에_있던_가게는_남긴다(self):
        shown = {"name": "해천어부", "category": "restaurant", "confidence": 0.8}
        result = self._run(["부산", "해천어부"], [shown], REEL_25)
        self.assertEqual([p["name"] for p in result], ["해천어부"])

    def test_띄어쓰기나_대안_표기가_달라도_1차_후보와_같으면_남긴다(self):
        shown = {"name": "카페 명월", "nameCandidates": ["카페 명월", "명월카페"], "category": "cafe"}
        result = self._run(["김해", "명월카페"], [shown], REEL_25)
        self.assertEqual([p["name"] for p in result], ["카페 명월"])

    def test_지역명_후보만으로는_가게_이름을_뒷받침하지_않는다(self):
        guessed = {"name": "부산밀면집", "category": "restaurant"}
        result = self._run(["부산", "경기도"], [guessed], REEL_92)
        self.assertEqual(result, [])

    def test_이름이_적힌_게시물은_1차_후보에_없던_보정_이름도_그대로_둔다(self):
        # 장소 있는 영상(1번 "카페명월" 등)은 2차가 철자를 고쳐 1차 후보와 다른 이름을 내도 지금처럼 남긴다.
        corrected = {"name": "도째비골해랑전망대", "category": "attraction", "confidence": 0.8}
        result = self._run(["묵호", "해랑전망대"], [corrected], "제목: 묵호 노는법 #묵호여행")
        self.assertEqual([p["name"] for p in result], ["도째비골해랑전망대"])
        unrelated = {"name": "바람의언덕전망대", "category": "attraction", "confidence": 0.8}
        result = self._run(["묵호"], [unrelated], "제목: 묵호 노는법 #묵호여행")
        self.assertEqual([p["name"] for p in result], ["바람의언덕전망대"])


class AreaNamePromptTest(unittest.TestCase):
    def test_가게_이름_없이_지역_동네_이름만_있으면_대신_넣지_말라고_한다(self):
        # 14번("전주 한옥마을 카페 추천" → 전주한옥마을), 16번(#광안리 #해운대 → 광안리·해운대).
        prompt = extract_places.FILTER_PROMPT
        self.assertIn("그 지역·동네 이름을 대신 장소로 넣지 마세요", prompt)
        self.assertIn("영상이 그 동네·관광지 자체를 둘러보며 소개할 때만", prompt)

    def test_동네_예시가_맨_동네_이름을_장소로_쓰라고_하지_않는다(self):
        # 예전 예시 '"해운대"처럼 … 그 동네/랜드마크만 name으로'가 맨 "해운대"를 장소로 내게 했다.
        self.assertNotIn('"해운대"처럼', extract_places.FILTER_PROMPT)


if __name__ == "__main__":
    unittest.main()

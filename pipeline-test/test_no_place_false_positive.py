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
    def test_이름을_댓글이나_DM이나_프로필로_돌렸다고_분명히_쓴_설명을_알아본다(self):
        for text in (
            REEL_25,
            REEL_92,
            "장소는 고정 댓글에 있어요",
            "상호명은 DM 주세요",
            "가게 이름은 프로필 링크에서 확인해 주세요",
            "업체 정보는 고정댓글에 있어요!\n#강릉카페 #강릉여행",
            "가게명은 댓글로 알려드릴게요🙏",
            "매장명·주소는 프로필 참고",
            "가게 위치는 프로필 링크 참고",
            "여기 어딘지 궁금하면 댓글 달아주세요! DM으로 보내드릴게요",
            "댓글에 '맛집' 적어주시면 가게 정보 디엠 드려요",
            # 장소 이름을 숨기는 표현(PR #629 재검증 지적)
            "여기 어딘지는 댓글 확인!\n#부산여행 #부산카페",
            "어디인지 궁금하면 프로필 링크 참고",
            "위치 문의는 DM 주세요",
            "장소 문의는 디엠으로 부탁드려요",
        ):
            with self.subTest(text=text[:24]):
                self.assertTrue(extract_places.withholds_place_name(text))

    def test_이름이_적혔거나_이름을_돌린다는_말이_아니면_아니다(self):
        for text in (
            None,
            "",
            "제목: 35년 전통 레전드 호떡?! #순고후문호떡 #순천맛집",
            "📍해천어부 서울 종로구 돈화문로11다길 32",
            "구독 좋아요 댓글 부탁드려요! #부산여행",
            "제목: 전주 한옥마을 카페 추천 #전주 #전주한옥마을",
            "주소: 부산 해운대구 구남로 12 (댓글로 후기 남겨 주세요)",
            # 이름이 적힌 게시물의 고정댓글·프로필·매장 DM·댓글 이벤트 안내(PR #629 검토 지적)
            "📍카페명월\n위치는 프로필 링크 참고",
            "📍해천어부 서울 종로구\n예약은 매장 DM",
            "📍가게명\n자세한 정보는 고정댓글",
            "#여기는해천어부 가게 위치는 프로필 링크 참고",
            "상호: 카페명월 / 주소는 고정댓글 확인",
            "망원시장 고로케 맛집! 가게 이름은 프로필에",
            # 이름이 없어도 이름을 돌린다는 말이 아니다
            "이벤트: 댓글 남겨주시면 추첨해 보내드려요",
            "댓글 남겨주신 분 중 3분께 기프티콘 보내드려요",
            "자세한 정보는 고정댓글 확인",
            "예약 문의는 매장 DM으로",
            "고정댓글 이벤트 확인해 주세요",
            "가게 #맛집 댓글",
            "카페 분위기 최고 다들 댓글로 추천해 주세요",
            # 시청자에게 의견·추천을 묻는 참여 유도 문구(PR #629 재검증 지적)
            "가보고 싶은 장소는 댓글로 알려주세요",
            "여러분이 좋아하는 부산 장소는 댓글로 남겨 주세요!\n#부산여행 #부산가볼만한곳",
            "다음 영상에서 갈 장소는 댓글로 추천해 주세요 🙏",
            "궁금한 위치는 댓글로 알려 주시면 다음에 가 볼게요",
        ):
            with self.subTest(text=text):
                self.assertFalse(extract_places.withholds_place_name(text))

    def test_이름을_돌린_게시물이면_두_호출_모두에_짐작하지_말라는_안내를_붙인다(self):
        parts = extract_places._build_parts(None, None, None, "P", post_description=REEL_25)
        joined = "\n".join(p["text"] for p in parts if "text" in p)
        self.assertIn(extract_places.WITHHELD_NAME_NOTE, joined)

    def test_이름이_적힌_게시물에는_안내를_붙이지_않는다(self):
        for description in ("#순고후문호떡 #순천맛집", "📍카페명월\n위치는 프로필 링크 참고"):
            with self.subTest(description=description):
                parts = extract_places._build_parts(None, None, None, "P", post_description=description)
                joined = "\n".join(p["text"] for p in parts if "text" in p)
                self.assertNotIn(extract_places.WITHHELD_NAME_NOTE, joined)


class WithheldNamePlacesTest(unittest.TestCase):
    def _run(self, candidates: list, filter_places: list, description: str | None, is_place_content: bool = True):
        def fake(parts, model, api_key, operation, parse):
            if operation.endswith("collect"):
                return parse(json.dumps({"isPlaceContent": is_place_content, "candidates": candidates},
                                        ensure_ascii=False))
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

    def test_2차가_철자를_고친_이름도_1차_후보와_한_글자_차이면_남긴다(self):
        # 화면 글자를 1차가 "해천어보"로 읽고 2차가 "해천어부"로 고친 경우(PR #629 검토 지적).
        corrected = {"name": "해천어부", "nameCandidates": ["해천어부"], "category": "restaurant"}
        result = self._run(["부산", "해천어보"], [corrected], REEL_25)
        self.assertEqual([p["name"] for p in result], ["해천어부"])
        corrected = {"name": "카페 명월.", "category": "cafe"}
        result = self._run(["카페·명월"], [corrected], REEL_25)
        self.assertEqual([p["name"] for p in result], ["카페 명월."])

    def test_1차_후보와_비슷하지_않은_이름은_철자_보정으로_치지_않는다(self):
        guessed = {"name": "카페달빛", "category": "cafe"}
        result = self._run(["카페명월"], [guessed], REEL_25)
        self.assertEqual(result, [])

    def test_지역명_후보만으로는_가게_이름을_뒷받침하지_않는다(self):
        for name in ("부산밀면집", "경기도 니모마을", "경기 니모마을", "강원도감자집"):
            with self.subTest(name=name):
                guessed = {"name": name, "category": "restaurant"}
                result = self._run(["부산", "경기도", "경기", "강원도"], [guessed], REEL_92)
                self.assertEqual(result, [])

    def test_동네_이름_후보에_장소_종류가_붙은_더_구체적인_장소는_남긴다(self):
        # 1차 후보의 동네 이름(광안리·해운대)에 해수욕장·시장 같은 장소 종류가 붙은 이름(PR #629 재검증 지적).
        for name, candidates in (
            ("광안리해수욕장", ["광안리"]),
            ("해운대 해수욕장", ["부산", "해운대"]),
            ("을지로 골목", ["을지로"]),
        ):
            with self.subTest(name=name):
                place = {"name": name, "category": "attraction"}
                result = self._run(candidates, [place], REEL_25)
                self.assertEqual([p["name"] for p in result], [name])

    def test_동네_이름에_메뉴를_붙이거나_넓은_지역에_장소_종류를_붙인_이름은_근거로_치지_않는다(self):
        for name, candidates in (
            ("해운대바다김밥", ["해운대"]),
            ("광안리 니모마을", ["광안리"]),
            ("부산시장", ["부산"]),
            ("경기도공원", ["경기도"]),
        ):
            with self.subTest(name=name):
                guessed = {"name": name, "category": "restaurant"}
                result = self._run(candidates, [guessed], REEL_25)
                self.assertEqual(result, [])

    def test_광역_도_이름은_지역_이름이다(self):
        for name in ("경기도", "강원도", "충청북도", "전라남도", "경상북도", "강원특별자치도", "경기 도"):
            with self.subTest(name=name):
                self.assertTrue(extract_places._is_area_name(name))
        for name in ("독도", "외도", "카페명월"):
            with self.subTest(name=name):
                self.assertFalse(extract_places._is_area_name(name))

    def test_이름이_적힌_게시물은_1차_후보에_없던_보정_이름도_그대로_둔다(self):
        # 장소 있는 영상(1번 "카페명월" 등)은 2차가 철자를 고쳐 1차 후보와 다른 이름을 내도 지금처럼 남긴다.
        corrected = {"name": "도째비골해랑전망대", "category": "attraction", "confidence": 0.8}
        result = self._run(["묵호", "해랑전망대"], [corrected], "제목: 묵호 노는법 #묵호여행")
        self.assertEqual([p["name"] for p in result], ["도째비골해랑전망대"])
        unrelated = {"name": "바람의언덕전망대", "category": "attraction", "confidence": 0.8}
        result = self._run(["묵호"], [unrelated], "제목: 묵호 노는법 #묵호여행")
        self.assertEqual([p["name"] for p in result], ["바람의언덕전망대"])

    def test_이름이_적힌_게시물의_고정댓글_안내로는_설명에만_있는_이름을_지우지_않는다(self):
        # 음식만 나와 1차가 설명의 이름을 후보에 안 넣어도 2차가 설명의 📍 이름을 내면 남는다(PR #629 검토 지적).
        shown = {"name": "카페명월", "category": "cafe", "confidence": 0.8}
        result = self._run(["김해"], [shown], "📍카페명월\n위치는 프로필 링크 참고 #김해카페")
        self.assertEqual([p["name"] for p in result], ["카페명월"])

    def test_1차가_장소_아님이라_한_경로_625에서는_2차_장소를_지우지_않는다(self):
        # 1차 isPlaceContent=false·후보 0개, 설명 단서로 2차를 부른 경우(#625). 후보가 없어 지우기 규칙을 쓰면 다 빠진다.
        shown = {"name": "순고후문호떡", "category": "restaurant", "confidence": 0.9}
        description = "📍순고후문호떡 순천 35년 전통\n위치는 프로필 링크"
        result = self._run([], [shown], description, is_place_content=False)
        self.assertEqual([p["name"] for p in result], ["순고후문호떡"])
        self.assertLessEqual(result[0]["confidence"], extract_places.NOT_PLACE_OVERRIDE_MAX_CONFIDENCE)

    def test_1차가_장소_아님이면_이름_돌림_단서가_걸려도_지우기_규칙을_쓰지_않는다(self):
        # 단서 판단이 나중에 넓어져도 #625 경로는 지우기 규칙과 분리돼 있어야 한다.
        shown = {"name": "순고후문호떡", "category": "restaurant", "confidence": 0.9}
        with mock.patch.object(extract_places, "withholds_place_name", return_value=True):
            result = self._run([], [shown], "📍순고후문호떡 #순천맛집", is_place_content=False)
        self.assertEqual([p["name"] for p in result], ["순고후문호떡"])


class AreaNamePromptTest(unittest.TestCase):
    def test_가게_이름_없이_지역_동네_이름만_있으면_가게_대신_넣지_말라고_한다(self):
        # 14번(제목의 관광지·지역 이름만), 16번(동네 해시태그만).
        prompt = extract_places.FILTER_PROMPT
        self.assertIn("그 지역·동네 이름을 가게 대신 장소로 넣지 마세요", prompt)
        self.assertIn("동네·관광지 자체", prompt)

    def test_관광지_이름은_빼라는_목록에_넣지_않는다(self):
        # 정답이 관광지(한옥마을·문화마을)나 동네 자체인 영상을 빼게 하지 않는다(PR #629 검토 지적).
        self.assertNotIn("지역·동네·관광지 이름", extract_places.FILTER_PROMPT)

    def test_동네_예시가_맨_동네_이름을_장소로_쓰라고_하지_않는다(self):
        # 예전 예시 '"해운대"처럼 … 그 동네/랜드마크만 name으로'가 맨 "해운대"를 장소로 내게 했다.
        self.assertNotIn('"해운대"처럼', extract_places.FILTER_PROMPT)

    def test_운영_프롬프트에_평가_세트_영상의_문구를_넣지_않는다(self):
        # specs/2026-11-01-extraction-grounding.md, ADR 0031: 특정 영상의 정답·제목을 운영 프롬프트에 넣지 않는다.
        for prompt in (extract_places.FILTER_PROMPT, extract_places.WITHHELD_NAME_NOTE):
            for phrase in ("광안리", "한옥마을", "바다김밥", "해운대"):
                with self.subTest(phrase=phrase):
                    self.assertNotIn(phrase, prompt)


if __name__ == "__main__":
    unittest.main()

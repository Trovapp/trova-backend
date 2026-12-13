"""location_coords.py 회귀 검사(T76). 실행: python3 -m unittest test_location_coords (eval/place-extract 폴더에서, 카카오 호출 없음 — 가짜 검색)."""
import unittest

import location_coords

ADDR = "대전 동구 역전시장길 54"
TESTS = [
    {"case": "56-youtube_shorts-대전", "url": "u56", "expected": "[]", "answer_address": ADDR},
    {"case": "90-instagram_reels-부산", "url": "u90", "expected": "[]", "answer_address": "못찾는주소"},
    {"case": "1-youtube_shorts-김해", "url": "u1", "expected": '["가야랜드"]'},
]


def fake_answer(row, cache):
    address = row["address_or_kakao_url"]
    cache[address] = None if address == "못찾는주소" else [36.33, 127.43]
    return tuple(cache[address]) if cache[address] else None


class FillTest(unittest.TestCase):
    def test_정답_좌표_반경_안에서만_찾고_정답_주소별로_캐시한다(self):
        searched = []

        def search(name, center):
            searched.append((name, center))
            return [{"y": "36.3301", "x": "127.4302"}] if name == "역전시장" else []

        records = [
            {"case": "56-youtube_shorts-대전", "output": ["역전시장", "없는가게"]},
            {"case": "56-youtube_shorts-대전", "output": ["역전시장"]},       # 같은 이름은 캐시에서
            {"case": "56-youtube_shorts-대전", "output": None},              # 처리 실패는 건너뜀
            {"case": "56-youtube_shorts-대전", "output": ["이미있음"]},
            {"case": "90-instagram_reels-부산", "output": ["역전시장"]},      # 정답 좌표가 없으면 찾지 않음
            {"case": "1-youtube_shorts-김해", "output": ["가야랜드"]},         # 이름 채점 영상은 찾지 않음
        ]
        answers, names = {}, {ADDR: {"이미있음": [1.0, 2.0]}}
        location_coords.fill(TESTS, records, answers, names, answer_lookup=fake_answer, search=search)
        self.assertEqual(searched, [("역전시장", (36.33, 127.43)), ("없는가게", (36.33, 127.43))])
        self.assertEqual(names[ADDR]["역전시장"], [36.3301, 127.4302])
        self.assertIsNone(names[ADDR]["없는가게"])  # 지역 안 결과 없음 → null(위치 못 찾음, 틀림)
        self.assertEqual(names[ADDR]["이미있음"], [1.0, 2.0])
        self.assertNotIn("못찾는주소", names)
        self.assertEqual(answers, {ADDR: [36.33, 127.43], "못찾는주소": None})

    def test_키워드_검색에_정답_좌표와_반경을_넣는다(self):
        calls = []

        def fake_kakao(path, params):
            calls.append((path, params))
            return {"documents": []}

        original = location_coords.score.kakao
        location_coords.score.kakao = fake_kakao
        try:
            self.assertEqual(location_coords.kakao_keyword_near("역전시장", (36.33, 127.43)), [])
        finally:
            location_coords.score.kakao = original
        self.assertEqual(calls, [("/v2/local/search/keyword.json",
                                  {"query": "역전시장", "size": 1, "y": 36.33, "x": 127.43,
                                   "radius": location_coords.NAME_SEARCH_RADIUS_M})])
        self.assertLessEqual(location_coords.NAME_SEARCH_RADIUS_M, 20000)  # 카카오 radius 최대 20km


if __name__ == "__main__":
    unittest.main()

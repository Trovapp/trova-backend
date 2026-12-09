"""location_coords.py 회귀 검사(T76). 실행: python3 -m unittest test_location_coords (eval/place-extract 폴더에서, 카카오 호출 없음 — 가짜 검색)."""
import unittest

import location_coords

TESTS = [
    {"case": "56-youtube_shorts-대전", "url": "u56", "expected": "[]", "answer_address": "대전 동구 역전시장길 54"},
    {"case": "1-youtube_shorts-김해", "url": "u1", "expected": '["가야랜드"]'},
]


def fake_answer(row, cache):
    cache[row["address_or_kakao_url"]] = [36.33, 127.43]


class FillTest(unittest.TestCase):
    def test_위치_채점_영상의_출력_이름만_찾고_캐시에_있으면_다시_부르지_않는다(self):
        searched = []

        def search(name):
            searched.append(name)
            return [{"y": "36.3301", "x": "127.4302"}] if name == "역전시장" else []

        records = [
            {"case": "56-youtube_shorts-대전", "output": ["역전시장", "없는가게"]},
            {"case": "56-youtube_shorts-대전", "output": ["역전시장"]},       # 같은 이름은 캐시에서
            {"case": "56-youtube_shorts-대전", "output": None},              # 처리 실패는 건너뜀
            {"case": "1-youtube_shorts-김해", "output": ["가야랜드"]},         # 이름 채점 영상은 찾지 않음
        ]
        answers, names = {}, {"이미있음": [1.0, 2.0]}
        records.append({"case": "56-youtube_shorts-대전", "output": ["이미있음"]})
        location_coords.fill(TESTS, records, answers, names, answer_lookup=fake_answer, search=search)
        self.assertEqual(searched, ["역전시장", "없는가게"])
        self.assertEqual(names["역전시장"], [36.3301, 127.4302])
        self.assertIsNone(names["없는가게"])  # 카카오 결과 없음 → null로 캐시(다시 부르지 않음)
        self.assertEqual(names["이미있음"], [1.0, 2.0])
        self.assertNotIn("가야랜드", names)
        self.assertEqual(answers, {"대전 동구 역전시장길 54": [36.33, 127.43]})


if __name__ == "__main__":
    unittest.main()

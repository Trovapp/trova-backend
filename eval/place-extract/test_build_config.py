"""build_config.py 회귀 검사(T76). 실행: python3 -m unittest test_build_config (eval/place-extract 폴더에서, API 호출 없음)."""
import json
import re
import unittest

import build_config


class BuildConfigTest(unittest.TestCase):
    def test_정답에서_만든_tests가_지금_설정과_같다(self):
        text = build_config.CONFIG.read_text(encoding="utf-8")
        committed = re.split(r"^tests:.*\n", text, maxsplit=1, flags=re.M)[1]
        generated = build_config.render(build_config.build_tests("all", 1000))
        self.assertEqual(generated.split("\n", 1)[1], committed)

    def test_주소만_정답은_위치_채점_주소를_붙이고_빈_정답은_그대로다(self):
        tests = {t["description"].split("-", 1)[0]: t["vars"] for t in build_config.build_tests("all", 1000)}
        self.assertEqual(len(tests), 100)
        self.assertEqual(tests["56"], {"url": "https://www.youtube.com/shorts/PmGL2_QdGhA", "expected": "[]",
                                       "answer_address": "대전 동구 역전시장길 54"})
        empty = sorted(int(no) for no, v in tests.items() if v["expected"] == "[]" and "answer_address" not in v)
        self.assertEqual(empty, [5, 14, 15, 16, 25, 40, 65, 91, 92])  # '장소 없음' 정답 9개
        self.assertNotIn("answer_address", tests["1"])

    def test_늦게_옮긴_정답_6개는_사용자_정답_문서의_장소다(self):
        # 71·75·77·84·85·86은 정답이 answers.csv에 늦게 옮겨졌을 뿐 '장소 없음'이 아니다(사용자 정답 문서 2026-12-10).
        tests = {t["description"].split("-", 1)[0]: t["vars"] for t in build_config.build_tests("all", 1000)}
        expected = {"71": ["김종구식맛치킨 전주점"], "75": ["가평화로산장"], "77": ["통영중앙시장"],
                    "84": ["평창 알파인코스터"], "85": ["문발애직화불백"], "86": ["두물머리 연핫도그"]}
        for no, names in expected.items():
            self.assertEqual(json.loads(tests[no]["expected"]), names)
            self.assertNotIn("answer_address", tests[no])


if __name__ == "__main__":
    unittest.main()

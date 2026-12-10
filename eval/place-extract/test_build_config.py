"""build_config.py 회귀 검사(T76). 실행: python3 -m unittest test_build_config (eval/place-extract 폴더에서, API 호출 없음)."""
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
        for no in ("71", "75", "77", "84", "85", "86"):
            self.assertEqual(tests[no]["expected"], "[]")
            self.assertNotIn("answer_address", tests[no])
        self.assertNotIn("answer_address", tests["1"])


if __name__ == "__main__":
    unittest.main()

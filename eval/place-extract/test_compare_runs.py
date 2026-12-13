"""compare_runs.py 회귀 검사(#623). 실행: python3 -m unittest test_compare_runs (eval/place-extract 폴더에서, API 호출 없음)."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import compare_runs

TESTS = [{"case": f"{n}-youtube_shorts-테스트", "url": f"https://www.youtube.com/shorts/{n}", "expected": "[]"} for n in (1, 2)]
ROOTS = {"before": Path("before"), "after": Path("after")}


def result(daily_quota=False):
    return {"exitCode": 0 if not daily_quota else 1, "seconds": 1.0, "output": None if daily_quota else [],
            "notPlace": False, "collectCandidates": None, "dailyQuota": daily_quota, "context": None, "geminiAttempts": 1}


def cases(path: Path) -> list[str]:
    if not path.exists():
        return []
    return [json.loads(line)["case"] for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


class RunAllTest(unittest.TestCase):
    def run_all(self, out: Path, runner):
        with patch.object(compare_runs.time, "sleep"):
            compare_runs.run_all(TESTS, ROOTS, out, {}, "model", 0, runner=runner)

    def test_하루_한도에_걸린_기록은_쓰지_않고_멈춘다(self):
        calls = []

        def runner(root, url, env):
            calls.append((root.name, url))
            return result(daily_quota=len(calls) == 3)  # 2번 영상의 전(before)에서 한도

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            with self.assertRaises(SystemExit):
                self.run_all(out, runner)
            self.assertEqual(cases(out / "before.jsonl"), [TESTS[0]["case"]])
            self.assertEqual(cases(out / "after.jsonl"), [TESTS[0]["case"]])

    def test_다시_실행하면_한도에_걸린_영상부터_이어_돈다(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            with self.assertRaises(SystemExit):
                self.run_all(out, lambda root, url, env: result(daily_quota=url.endswith("/2")))
            calls = []

            def runner(root, url, env):
                calls.append((root.name, url))
                return result()

            self.run_all(out, runner)
            self.assertEqual(calls, [("before", TESTS[1]["url"]), ("after", TESTS[1]["url"])])
            self.assertEqual(cases(out / "before.jsonl"), [t["case"] for t in TESTS])
            self.assertEqual(cases(out / "after.jsonl"), [t["case"] for t in TESTS])


class LoadTestsTest(unittest.TestCase):
    def test_주소만_정답인_영상도_불러오고_주소를_붙인다(self):
        text = "\n".join([
            '  - description: "56-youtube_shorts-대전"',
            '    vars: {url: "https://www.youtube.com/shorts/a", expected: "[]", answer_address: "대전 동구 역전시장길 54"}',
            '  - description: "1-youtube_shorts-김해"',
            '    vars: {url: "https://www.youtube.com/shorts/b", expected: "[\\"가야랜드\\"]"}',
        ])
        tests = compare_runs.load_tests(text)
        self.assertEqual([t["case"] for t in tests], ["56-youtube_shorts-대전", "1-youtube_shorts-김해"])
        self.assertEqual(tests[0]["answer_address"], "대전 동구 역전시장길 54")
        self.assertEqual(tests[1]["expected"], '["가야랜드"]')
        self.assertNotIn("answer_address", tests[1])

    def test_지금_설정은_100개이고_위치_채점은_5개다(self):
        tests = compare_runs.load_tests()
        self.assertEqual(len(tests), 100)
        located = sorted(int(t["case"].split("-", 1)[0]) for t in tests if "answer_address" in t)
        self.assertEqual(located, [56, 90, 95, 96, 98])
        empty = sorted(int(t["case"].split("-", 1)[0]) for t in tests if t["expected"] == "[]" and "answer_address" not in t)
        self.assertEqual(empty, [5, 14, 15, 16, 25, 40, 65, 91, 92])  # '장소 없음' 9개(71·75·77·84·85·86은 장소 정답)


if __name__ == "__main__":
    unittest.main()

"""분석 품질 지표(T89) — 1차 후보 수를 결과 JSON에 싣는다. 장소 0곳이 "1차 후보 없음"인지 "후보는 있었으나 모두 빠짐"인지
서버가 나눌 근거다. 추출 동작은 바꾸지 않는다.
실행: python3 -m unittest test_quality_fields (pipeline-test 폴더에서). Gemini는 부르지 않는다(가짜 응답)."""
import contextlib
import io
import unittest
from unittest import mock

import extract_places
import run_pipeline


def _extract(collect_candidates: list, filter_places: list) -> list:
    def fake(parts, model, api_key, operation, parse):
        if operation.endswith("collect"):
            return True, collect_candidates
        return filter_places

    with mock.patch.object(extract_places, "load_api_key", return_value="k"), \
            mock.patch.object(extract_places, "call_gemini_with_repair", side_effect=fake), \
            contextlib.redirect_stderr(io.StringIO()):
        return extract_places.extract_places(transcript="부산 여행")


class CandidateCountTest(unittest.TestCase):
    def setUp(self):
        extract_places.EXTRACTION_STATS.clear()

    def test_1차_후보_수를_남긴다(self):
        _extract(["해운대", "황금집", "부산"], [{"name": "황금집", "region": "부산", "category": "restaurant"}])
        self.assertEqual(extract_places.EXTRACTION_STATS["candidates"], 3)

    def test_2차가_모두_걸러도_1차_후보_수는_그대로다(self):
        places = _extract(["해운대", "황금집"], [])
        self.assertEqual(places, [])
        self.assertEqual(extract_places.EXTRACTION_STATS["candidates"], 2)

    def test_1차_후보가_없으면_0을_남긴다(self):
        _extract([], [])
        self.assertEqual(extract_places.EXTRACTION_STATS["candidates"], 0)

    def test_결과에_후보_수를_싣고_모르면_싣지_않는다(self):
        self.assertEqual(run_pipeline.quality_fields(), {})
        extract_places.EXTRACTION_STATS["candidates"] = 4
        self.assertEqual(run_pipeline.quality_fields(), {"candidateCount": 4})


if __name__ == "__main__":
    unittest.main()

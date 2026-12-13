"""report_t87·abba-t87-quiet 계획 시험(도커·네트워크 없이). 사용: python3 -m unittest test_report_t87  (이 폴더에서)"""
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "07-memory-aware-limits" / "reproduce"))
import report_t87 as report  # noqa: E402
import t83_safety as safety  # noqa: E402

LINE = ("2026-12-14T01:04:53.446+09:00  INFO 1 --- [ntainer#3-1-C-1] c.t.b.service.PlaceExtractionService     : "
        "ProcessingJob {id} Python 자원: Python CPU 121ms · 자식 CPU {child}ms · Python 최대 메모리 31.2MiB · 요청 1648.3KiB"
        " · 단계 CPU download {d}ms · audio {a}ms · frames {f}ms · gemini 35ms")


class ReportTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)

    def test_단계_CPU를_읽는다(self):
        jobs, fb = report.parse_log(LINE.format(id=3, child=1500, d=400, a=120, f=900))
        self.assertEqual(jobs[3]["child_ms"], 1500)
        self.assertEqual(jobs[3]["python_ms"], 121)
        self.assertEqual(jobs[3]["stages"], {"download": 400, "audio": 120, "frames": 900, "gemini": 35})
        self.assertEqual(fb, {"keyframe_fallback": 0, "audio_copy_failed": 0})

    def test_단계_CPU가_없는_예전_JAR_줄은_단계를_비운다(self):
        jobs, _ = report.parse_log("ProcessingJob 1 Python 자원: Python CPU 93ms · 자식 CPU 1485ms · 요청 1.0KiB")
        self.assertEqual(jobs[1]["child_ms"], 1485)
        self.assertEqual(jobs[1]["stages"], {})

    def test_회차와_영상을_묶고_전후_중앙값과_폴백을_낸다(self):
        rows = []
        logs = {
            "r1-before": [(1, 1500, 400, 120, 900)],
            "r2-after": [(1, 600, 400, 20, 150)],
        }
        for run, entries in logs.items():
            jar = run.split("-", 1)[1]
            rows.append({"run": run, "jar": jar, "stage": "u0-a3-p0",
                         "jobs": [{"jobId": e[0], "url": "https://www.instagram.com/reel/DX-rrm8BHCr/", "job_status": "DONE",
                                   "done_s": 120.0} for e in entries]})
            text = "\n".join(LINE.format(id=e[0], child=e[1], d=e[2], a=e[3], f=e[4]) for e in entries)
            if jar == "after":
                text += "\n[frames] 키프레임 추출 7/8장 — 예전 방식으로 다시: x"
            (self.dir / f"app-{run}.log").write_text(text, encoding="utf-8")
        (self.dir / "results.json").write_text(json.dumps({"meta": {}, "rows": rows}), encoding="utf-8")
        got, fallbacks = report.collect(self.dir)
        self.assertEqual([r["video"] for r in got], ["DX-rrm8BHCr", "DX-rrm8BHCr"])
        self.assertEqual(fallbacks["r2-after"]["keyframe_fallback"], 1)
        text = report.render(got, fallbacks)
        self.assertIn("| DX-rrm8BHCr | 1/1 | 1500 → 600 (-60%) | 120 → 20 (-83%) | 900 → 150 (-83%) | 1020 → 170 (-83%) |", text)


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.plan = json.loads((HERE / "plans" / "abba-t87-quiet.json").read_text(encoding="utf-8"))

    def test_같은_JAR로_전만_두_값을_끈다(self):
        self.assertEqual(self.plan["app_env_by_jar"]["before"], {"PIPELINE_FRAME_KEYFRAMES": "0", "PIPELINE_AUDIO_COPY": "0"})
        self.assertEqual(self.plan["app_env_by_jar"]["after"], {"PIPELINE_FRAME_KEYFRAMES": "1", "PIPELINE_AUDIO_COPY": "1"})
        self.assertEqual(self.plan["order"].split(), ["before", "after", "after", "before"])

    def test_조용한_단계는_분석_3건이고_몫은_회차당_15(self):
        stage = self.plan["stages"][0]
        self.assertEqual((stage["users"], stage["analyses"], stage["photos"]), (0, 3, 0))
        self.assertEqual(safety.stage_allowance(self.plan, stage), 15)

    def test_영상은_계획_목록에서_3개(self):
        urls = safety.plan_urls(self.plan, ["https://www.instagram.com/reel/other/"])
        self.assertEqual(len(urls), 3)
        self.assertEqual(urls[0], "https://www.instagram.com/reel/DQRNtv2kvpJ/")

    def test_계획_목록이_없으면_파일_목록_잘못되면_거절(self):
        self.assertEqual(safety.plan_urls({}, ["a"]), ["a"])
        for bad in ([], ["http://example.com/x"], ["https://www.instagram.com/reel/A/"] * 2, "https://www.instagram.com/reel/A/"):
            with self.assertRaises(ValueError):
                safety.plan_urls({"urls": bad}, [])

    def test_compose가_두_값을_앱에_넘긴다(self):
        compose = (HERE.parent / "07-memory-aware-limits" / "reproduce" / "compose.yml").read_text(encoding="utf-8")
        self.assertIn("PIPELINE_FRAME_KEYFRAMES: ${PIPELINE_FRAME_KEYFRAMES:-1}", compose)
        self.assertIn("PIPELINE_AUDIO_COPY: ${PIPELINE_AUDIO_COPY:-1}", compose)


if __name__ == "__main__":
    unittest.main()

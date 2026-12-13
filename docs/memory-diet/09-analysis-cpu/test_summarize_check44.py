"""check_ffmpeg44.sh 요약 판정. 실행(레포 루트): python3 -m unittest discover -s docs/memory-diet/09-analysis-cpu -p 'test_summarize_check44.py'"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import summarize_check44  # noqa: E402


def video(mode="mixed", calls=3, falls=0, slots=7):
    return {"video": "h264-540-32s", "afterMode": mode, "keyframeSlots": slots if mode == "mixed" else None,
            "afterKeyframeCalls": calls, "afterKeyframeFallbacks": falls,
            "beforeMedianFramesCpuMs": 1441, "afterMedianFramesCpuMs": 380,
            "beforeMedianAudioCpuMs": 183, "afterMedianAudioCpuMs": 76,
            "beforeMedianTotalCpuMs": 1623, "afterMedianTotalCpuMs": 456, "totalCpuChange": -0.719}


class JudgeTest(unittest.TestCase):
    def test_섞음_영상이_모두_되돌아가기_없이_쓰였으면_통과(self):
        self.assertTrue(summarize_check44.judge([video(), video(mode="unchanged", calls=0)]))

    def test_한_번이라도_되돌아갔거나_불리지_않았으면_실패(self):
        self.assertFalse(summarize_check44.judge([video(), video(falls=1)]))
        self.assertFalse(summarize_check44.judge([video(calls=0)]))

    def test_섞음_영상이_하나도_없으면_확인한_것이_없어_실패(self):
        self.assertFalse(summarize_check44.judge([video(mode="unchanged", calls=0)]))

    def test_표에_옵션과_전후_CPU를_적는다(self):
        text = summarize_check44.render({"ffmpeg": "ffmpeg version 4.4.2", "python": "3.10.12", "platform": "Linux",
                                         "method": "m", "keyframeSyncOption": "-vsync", "keyframeSyncRetried": False,
                                         "videos": [video()]})
        self.assertIn("`-vsync` (다른 옵션으로 다시 실행: False)", text)
        self.assertIn("| 3/0 | 1441 → 380 | 183 → 76 | 1623 → 456 | -72% |", text)
        self.assertIn("(a) 판정: 통과", text)


if __name__ == "__main__":
    unittest.main()

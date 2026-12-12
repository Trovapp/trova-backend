"""T87 오디오 추출: AAC는 다시 인코딩하지 않고 그대로(ADTS) 옮긴다. 실행: python3 -m unittest test_audio (pipeline-test 폴더에서).
ffmpeg가 없으면 영상 검사는 건너뛴다."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import extract_places
import run_pipeline

HAS_FFMPEG = shutil.which("ffmpeg") is not None and shutil.which("ffprobe") is not None


def _probe(stdout: str) -> subprocess.CompletedProcess:
    return subprocess.CompletedProcess(args=["ffprobe"], returncode=0, stdout=stdout, stderr="")


class AudioStreamTest(unittest.TestCase):
    def test_코덱_비트레이트_길이를_한_번에_읽는다(self):
        out = '{"streams": [{"codec_name": "aac", "bit_rate": "128000"}], "format": {"duration": "32.5"}}'
        with mock.patch.object(run_pipeline.subprocess, "run", return_value=_probe(out)) as run:
            info = run_pipeline.audio_stream(Path("v.mp4"))
        self.assertEqual(info, {"codec": "aac", "bit_rate": 128000, "duration": 32.5})
        self.assertEqual(run.call_count, 1)

    def test_소리_스트림이_없으면_None(self):
        with mock.patch.object(run_pipeline.subprocess, "run", return_value=_probe('{"format": {"duration": "9"}}')):
            self.assertIsNone(run_pipeline.audio_stream(Path("v.mp4")))
            self.assertFalse(run_pipeline.has_audio_stream(Path("v.mp4")))

    def test_비트레이트_길이가_없어도_소리는_있고_값은_None(self):
        out = '{"streams": [{"codec_name": "opus"}], "format": {}}'
        with mock.patch.object(run_pipeline.subprocess, "run", return_value=_probe(out)):
            self.assertEqual(run_pipeline.audio_stream(Path("v.webm")), {"codec": "opus", "bit_rate": None, "duration": None})

    def test_ffprobe가_실패하거나_JSON이_깨지면_소리_없음(self):
        failed = subprocess.CompletedProcess(args=["ffprobe"], returncode=1, stdout="", stderr="Invalid data")
        with mock.patch.object(run_pipeline.subprocess, "run", return_value=failed):
            self.assertIsNone(run_pipeline.audio_stream(Path("v.mp4")))
        with mock.patch.object(run_pipeline.subprocess, "run", return_value=_probe('{"streams": [{"codec_name": "aa')):
            self.assertIsNone(run_pipeline.audio_stream(Path("v.mp4")))


class AudioCommandTest(unittest.TestCase):
    def test_작은_AAC는_다시_인코딩하지_않고_ADTS로_옮긴다(self):
        cmd, out = run_pipeline.audio_command(Path("v.mp4"), Path("w"), {"codec": "aac", "bit_rate": 128000, "duration": 60.0})
        self.assertEqual(out, Path("w") / "audio.aac")
        self.assertEqual(cmd[cmd.index("-c:a") + 1], "copy")
        self.assertEqual(cmd[cmd.index("-f") + 1], "adts")
        self.assertEqual(cmd[cmd.index("-map") + 1], "0:a:0")
        self.assertNotIn("libmp3lame", cmd)

    def test_AAC가_아니거나_크거나_비트레이트를_모르면_예전처럼_mp3(self):
        for info in ({"codec": "opus", "bit_rate": 96000, "duration": 30.0},
                     {"codec": "aac", "bit_rate": 128000, "duration": 600.0},  # 9.6MB > 상한
                     {"codec": "aac", "bit_rate": None, "duration": 30.0},
                     {"codec": "aac", "bit_rate": 128000, "duration": None}):
            with self.subTest(info=info):
                cmd, out = run_pipeline.audio_command(Path("v.mp4"), Path("w"), info)
                self.assertEqual(out, Path("w") / "audio.mp3")
                self.assertEqual(cmd, run_pipeline.mp3_command(Path("v.mp4"), out))

    def test_mp3_명령은_예전과_같다(self):
        self.assertEqual(run_pipeline.mp3_command(Path("v.mp4"), Path("w/audio.mp3")), [
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-i", "v.mp4",
            "-vn", "-acodec", "libmp3lame", "-ar", "16000", "-ac", "1", "-b:a", "64k",
            str(Path("w/audio.mp3")),
        ])

    def test_끄면_AAC도_mp3(self):
        with mock.patch.object(run_pipeline, "AUDIO_COPY", False):
            _, out = run_pipeline.audio_command(Path("v.mp4"), Path("w"), {"codec": "aac", "bit_rate": 64000, "duration": 10.0})
        self.assertEqual(out.name, "audio.mp3")

    def test_옮기기가_실패하면_mp3로_다시_뽑는다(self):
        calls = []

        def fake_run(cmd, **kwargs):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 1 if "copy" in cmd else 0, "", "boom")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(run_pipeline.subprocess, "run", side_effect=fake_run):
            out = run_pipeline.extract_audio_for_gemini(Path("v.mp4"), Path(tmp),
                                                        {"codec": "aac", "bit_rate": 64000, "duration": 10.0})
        self.assertEqual(out.name, "audio.mp3")
        self.assertEqual(len(calls), 2)

    def test_옮기기가_실패하면_일부만_쓰인_aac를_지운다(self):
        def fake_run(cmd, **kwargs):
            if "copy" in cmd:
                Path(cmd[-1]).write_bytes(b"half")
                return subprocess.CompletedProcess(cmd, 1, "", "boom")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(run_pipeline.subprocess, "run", side_effect=fake_run):
            run_pipeline.extract_audio_for_gemini(Path("v.mp4"), Path(tmp), {"codec": "aac", "bit_rate": 64000, "duration": 10.0})
            self.assertFalse((Path(tmp) / "audio.aac").exists())

    def test_옮기기가_성공했다고_해도_빈_파일이면_mp3로_다시_뽑는다(self):
        calls = []

        def fake_run(cmd, **kwargs):
            calls.append(cmd)
            if "copy" in cmd:
                Path(cmd[-1]).write_bytes(b"")  # returncode 0인데 소리 패킷이 없는 경우
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(run_pipeline.subprocess, "run", side_effect=fake_run):
            out = run_pipeline.extract_audio_for_gemini(Path("v.mp4"), Path(tmp),
                                                        {"codec": "aac", "bit_rate": 64000, "duration": 10.0})
            self.assertFalse((Path(tmp) / "audio.aac").exists())
        self.assertEqual(out.name, "audio.mp3")
        self.assertEqual(calls[1], run_pipeline.mp3_command(Path("v.mp4"), out))

    def test_상한_4MiB까지는_옮기고_넘으면_mp3(self):
        # 131072bps = 초당 16384바이트, 256초 = 정확히 4MiB
        self.assertEqual(run_pipeline.AUDIO_COPY_MAX_BYTES, 4 * 1024 * 1024)
        at_limit = {"codec": "aac", "bit_rate": 131072, "duration": 256.0}
        over = {"codec": "aac", "bit_rate": 131072, "duration": 256.001}
        self.assertEqual(run_pipeline.audio_command(Path("v.mp4"), Path("w"), at_limit)[1].name, "audio.aac")
        self.assertEqual(run_pipeline.audio_command(Path("v.mp4"), Path("w"), over)[1].name, "audio.mp3")


class AudioMimeTest(unittest.TestCase):
    def test_ADTS는_Gemini_문서의_audio_aac로_보낸다(self):
        # 운영체제의 확장자 표(윈도 레지스트리 audio/vnd.dlna.adts 등)에 맡기지 않는다.
        self.assertEqual(extract_places.audio_mime(Path("audio.aac")), "audio/aac")

    def test_mp3는_예전과_같은_방식으로_정한다(self):
        import mimetypes
        self.assertEqual(extract_places.audio_mime(Path("audio.mp3")), mimetypes.guess_type("audio.mp3")[0] or "audio/mp3")


@unittest.skipUnless(HAS_FFMPEG, "ffmpeg 없음")
class AudioVideoTest(unittest.TestCase):
    def test_AAC_영상의_소리를_원본_패킷_그대로_옮긴다(self):
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.mp4"
            subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x284:rate=10:duration=3",
                            "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:v", "libx264", "-c:a", "aac", "-b:a", "96k",
                            "-shortest", str(video)], check=True)
            info = run_pipeline.audio_stream(video)
            self.assertEqual(info["codec"], "aac")
            out = run_pipeline.extract_audio_for_gemini(video, Path(tmp), info)
            self.assertEqual(out.name, "audio.aac")
            # 다시 인코딩하지 않았다: 옮긴 파일의 소리 패킷 크기 = 원본 + ADTS 머리(7바이트, CRC 없음).
            def packet_sizes(path):
                text = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "packet=size",
                                       "-of", "csv=p=0", str(path)], capture_output=True, text=True, check=True).stdout
                return [int(s.strip(",")) for s in text.split() if s.strip(",")]
            original = packet_sizes(video)
            self.assertGreater(len(original), 10)
            self.assertEqual(packet_sizes(out), [size + 7 for size in original])


if __name__ == "__main__":
    unittest.main()

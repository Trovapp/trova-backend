"""프레임 뽑기(#323). 실행: python3 -m unittest test_frames (pipeline-test 폴더에서). ffmpeg가 없으면 영상 검사는 건너뛴다."""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import unittest.mock
from pathlib import Path

import frames

HAS_FFMPEG = shutil.which("ffmpeg") is not None and shutil.which("ffprobe") is not None


def make_video(path: Path, seconds: float, gop: int) -> None:
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
                    "-i", f"testsrc2=size=360x640:rate=30:duration={seconds}", "-c:v", "libx264", "-g", str(gop),
                    "-keyint_min", str(gop), "-sc_threshold", "0", "-pix_fmt", "yuv420p", str(path)], check=True)


def psnr(a: Path, b: Path) -> float:
    err = subprocess.run(["ffmpeg", "-hide_banner", "-i", str(a), "-i", str(b), "-lavfi", "psnr", "-f", "null", "-"],
                         capture_output=True, text=True).stderr
    value = re.search(r"average:(\S+)", err).group(1)
    return float("inf") if value == "inf" else float(value)


class PickTest(unittest.TestCase):
    def test_구간_가운데_직전의_마지막_장면을_고른다(self):
        times = [i / 10 for i in range(80)]  # 0.0 ~ 7.9초, 10fps
        picks = frames._pick_like_fps_filter(times, 1.0, 8)
        self.assertEqual(picks, [0.4, 1.4, 2.4, 3.4, 4.4, 5.4, 6.4, 7.4])

    def test_영상_끝을_넘는_구간은_뽑지_않는다(self):
        times = [i / 30 for i in range(36)]  # 1.2초 영상, 구간 0.5초 하한
        self.assertEqual(len(frames._pick_like_fps_filter(times, 0.5, 8)), 2)

    def test_키프레임이_드물고_영상이_짧으면_전체_디코딩을_고른다(self):
        times = [i / 30 for i in range(600)]  # 20초
        picks = frames._pick_like_fps_filter(times, 20 / 8, 8)
        self.assertFalse(frames._seek_is_cheaper(times, [0.0, 10.0], picks))  # 10초마다 키프레임
        self.assertTrue(frames._seek_is_cheaper(times, [i / 30 for i in range(0, 600, 15)], picks))  # 0.5초마다
        self.assertFalse(frames._seek_is_cheaper(times, [], picks))


class KeyframeSlotTest(unittest.TestCase):
    """T87: 구간 안에 키프레임이 있으면 그 키프레임을, 없으면 예전 장면을 쓴다."""

    def test_구간_안_키프레임_중_가운데에_가장_가까운_것을_고르고_없으면_비운다(self):
        # 40초, 구간 5초(가운데 2.5·7.5·…), 키프레임 0·6·9·20·33초
        slots = frames._keyframe_slots([0.0, 6.0, 9.0, 20.0, 33.0], 0.0, 5.0, 8)
        self.assertEqual(slots, [0.0, 6.0, None, None, 20.0, None, 33.0, None])

    def test_구간_경계의_키프레임은_뒤_구간에_속한다(self):
        self.assertEqual(frames._keyframe_slots([5.0], 0.0, 5.0, 2), [None, 5.0])

    def test_시작_시각이_0이_아니어도_구간을_시작_기준으로_나눈다(self):
        self.assertEqual(frames._keyframe_slots([1.0, 3.9], 1.0, 2.0, 2), [1.0, 3.9])

    def test_가운데에서_같은_거리면_앞의_것을_고른다(self):
        self.assertEqual(frames._keyframe_slots([1.0, 4.0], 0.0, 5.0, 1), [1.0])

    def test_키프레임_구간이_있으면_섞은_방식의_비용이_더_작다(self):
        times = [i / 30 for i in range(32 * 30)]  # 32초 30fps, 5초마다 키프레임(운영 인스타)
        keys = [float(k) for k in range(0, 32, 5)]
        picks = frames._pick_like_fps_filter(times, 4.0, 8)
        slots = frames._keyframe_slots(keys, 0.0, 4.0, len(picks))
        self.assertEqual(sum(s is not None for s in slots), 7)
        mixed = frames._mixed_cost(times, keys, picks, slots)
        self.assertLess(mixed, frames._seek_cost(times, keys, picks) / 3)

    def test_키프레임_구간이_없거나_드물어_비싸면_섞지_않는다(self):
        times = [i / 30 for i in range(600)]  # 20초
        picks = frames._pick_like_fps_filter(times, 2.5, 8)
        # 키프레임 0초 하나: 첫 구간만 키프레임이고 나머지는 0초부터 풀어야 해 전체 디코딩보다 비싸다
        self.assertIsNone(frames._mixed_plan(times, [0.0], picks, 0.0, 2.5, codec="h264"))
        self.assertIsNone(frames._mixed_plan(times, [], picks, 0.0, 2.5, codec="h264"))

    def test_32초_5초_키프레임_영상은_섞은_방식을_고른다(self):
        times = [i / 30 for i in range(32 * 30)]
        keys = [float(k) for k in range(0, 32, 5)]
        picks = frames._pick_like_fps_filter(times, 4.0, 8)
        self.assertEqual(frames._mixed_plan(times, keys, picks, 0.0, 4.0, codec="h264"),
                         [0.0, 5.0, 10.0, 15.0, None, 20.0, 25.0, 30.0])

    def test_끄면_섞지_않는다(self):
        times = [i / 30 for i in range(32 * 30)]
        keys = [float(k) for k in range(0, 32, 5)]
        picks = frames._pick_like_fps_filter(times, 4.0, 8)
        original = frames.KEYFRAME_PICKS
        frames.KEYFRAME_PICKS = False
        try:
            self.assertIsNone(frames._mixed_plan(times, keys, picks, 0.0, 4.0, codec="h264"))
        finally:
            frames.KEYFRAME_PICKS = original


class KeyframeCommandTest(unittest.TestCase):
    def test_코덱마다_키프레임만_푸는_방법이_다르고_모르는_코덱은_쓰지_않는다(self):
        # 로컬 측정(T87): h264는 디코더 단계(-skip_frame)만 맞게 동작(-discard는 장면이 빠짐), vp9 디코더는 -skip_frame을
        # 무시해 모든 장면을 풀어서 읽기 단계(-discard)로 버려야 한다. 재 보지 않은 코덱(av1 등)은 예전 방식.
        self.assertEqual(frames.KEYFRAME_ONLY_INPUT["h264"], ["-skip_frame", "nokey"])
        self.assertEqual(frames.KEYFRAME_ONLY_INPUT["vp9"], ["-discard", "nokey"])
        self.assertNotIn("av1", frames.KEYFRAME_ONLY_INPUT)
        times = [i / 30 for i in range(32 * 30)]
        keys = [float(k) for k in range(0, 32, 5)]
        picks = frames._pick_like_fps_filter(times, 4.0, 8)
        self.assertIsNone(frames._mixed_plan(times, keys, picks, 0.0, 4.0, codec="av1"))
        self.assertIsNone(frames._mixed_plan(times, keys, picks, 0.0, 4.0, codec=None))
        self.assertIsNotNone(frames._mixed_plan(times, keys, picks, 0.0, 4.0, codec="vp9"))

    def test_패킷_시각과_함께_코덱_이름을_한_번에_읽는다(self):
        out = "0.000000,K__\n0.033333,___\nh264\n5.000000,K__\n"
        with unittest.mock.patch.object(frames.subprocess, "run",
                                        return_value=subprocess.CompletedProcess([], 0, out, "")) as run:
            self.assertEqual(frames._probe_packets(Path("v.mp4")), ([0.0, 0.033333, 5.0], [0.0, 5.0], "h264"))
        self.assertEqual(run.call_count, 1)

    def test_키프레임만_풀어_고른_시각만_줄여_저장한다(self):
        with unittest.mock.patch.object(frames, "_sync_index", 0):
            cmd = frames._keyframe_command(Path("v.mp4"), Path("out"), [0.0, 6.0, 20.5], 512, "h264")
        i = cmd.index("-i")
        self.assertEqual(cmd[i - 5:i], ["-threads", "1", "-skip_frame", "nokey", "-copyts"])
        vp9 = frames._keyframe_command(Path("v.mp4"), Path("out"), [0.0], 512, "vp9")
        j = vp9.index("-i")
        self.assertEqual(vp9[j - 5:j], ["-threads", "1", "-discard", "nokey", "-copyts"])
        vf = cmd[cmd.index("-vf") + 1]
        self.assertEqual(vf, "select='lt(abs(t-0.000000),0.001)+lt(abs(t-6.000000),0.001)+lt(abs(t-20.500000),0.001)',"
                             "scale=512:-1")
        self.assertEqual(cmd[cmd.index("-frames:v") + 1], "3")
        # 운영 ffmpeg 4.4에는 -fps_mode(5.1부터)가 없다 — 처음엔 4.4가 아는 -vsync를 쓴다.
        self.assertNotIn("-fps_mode", cmd)
        self.assertEqual(cmd[cmd.index("-vsync") + 1], "passthrough")
        self.assertTrue(cmd[-1].endswith("kf_%03d.jpg"))
        self.assertEqual(frames.KEYFRAME_SYNC_OPTIONS, [["-vsync", "passthrough"], ["-fps_mode", "passthrough"]])

    def test_옵션을_모르는_ffmpeg면_다음_옵션으로_한_번_다시_하고_기억한다(self):
        calls = []

        def fake_run(cmd, **kwargs):
            calls.append(cmd)
            if "-vsync" in cmd:  # ffmpeg 9.0.1의 실제 오류 문구
                return subprocess.CompletedProcess(cmd, 8, "", "Unrecognized option 'vsync'.\nError splitting the argument list")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with unittest.mock.patch.object(frames, "_sync_index", 0), \
                unittest.mock.patch.object(frames.subprocess, "run", side_effect=fake_run):
            first = frames._run_keyframe_command(Path("v.mp4"), Path("out"), [0.0], 512, "h264")
            second = frames._run_keyframe_command(Path("v.mp4"), Path("out"), [0.0], 512, "h264")
            self.assertEqual(frames._sync_index, 1)
        self.assertEqual((first.returncode, second.returncode), (0, 0))
        self.assertEqual([("-vsync" in c, "-fps_mode" in c) for c in calls], [(True, False), (False, True), (False, True)])

    def test_다른_이유로_실패하면_옵션을_바꾸지_않고_실패를_돌려준다(self):
        failed = subprocess.CompletedProcess([], 1, "", "v.mp4: Invalid data found when processing input")
        with unittest.mock.patch.object(frames, "_sync_index", 0), \
                unittest.mock.patch.object(frames.subprocess, "run", return_value=failed) as run:
            result = frames._run_keyframe_command(Path("v.mp4"), Path("out"), [0.0], 512, "h264")
            self.assertEqual(frames._sync_index, 0)
        self.assertEqual(result.returncode, 1)
        self.assertEqual(run.call_count, 1)

    def test_키프레임이_없는_구간은_예전과_같은_명령으로_번호만_구간대로_뽑는다(self):
        # Gemini 입력이 바이트 단위로 같으려면 같은 명령이어야 한다 — 출력 이름만 구간 번호를 따른다.
        picks = [0.4 + i for i in range(8)]
        old = frames._seek_commands(Path("v.mp4"), Path("out"), picks, 0.0, 512)
        new = frames._seek_commands(Path("v.mp4"), Path("out"), [picks[2], picks[5]], 0.0, 512, slots=[3, 6])
        old_args = {a: cmd for cmd in old for a in cmd if a.endswith(".jpg")}

        def inputs_and_filters(cmd, out_name):
            k = [a for a in cmd if a.endswith(".jpg")].index(out_name)
            ins = [cmd[j - 2] for j, a in enumerate(cmd) if a == "-i"]
            return ins[k], cmd[cmd.index(out_name) - 6:cmd.index(out_name) - 2]

        for name in ("out/frame_003.jpg", "out/frame_006.jpg"):
            name = str(Path(name))
            self.assertEqual(inputs_and_filters(new[0], name), inputs_and_filters(old_args[name], name))
        self.assertEqual([Path(a).name for a in new[0] if a.endswith(".jpg")], ["frame_003.jpg", "frame_006.jpg"])


class SeekCommandTest(unittest.TestCase):
    def test_입력마다_스레드_하나로_2곳씩_나눠_번호를_이어_붙인다(self):
        picks = [0.4 + i for i in range(8)]
        commands = frames._seek_commands(Path("v.mp4"), Path("out"), picks, 0.0, 512)
        self.assertEqual(len(commands), 4)
        outputs = []
        for cmd in commands:
            self.assertEqual(cmd.count("-i"), frames.SEEK_INPUTS_PER_CALL)
            for i, arg in enumerate(cmd):
                if arg == "-i":
                    self.assertEqual(cmd[i - 4:i - 2], ["-threads", "1"])
            outputs += [Path(a).name for a in cmd if a.endswith(".jpg")]
        self.assertEqual(outputs, [f"frame_{i:03d}.jpg" for i in range(1, 9)])

    def test_전체_디코딩도_스레드_하나로_연다(self):
        cmd = frames._full_decode_command(Path("v.mp4"), Path("out"), 8, 512, 2.0)
        i = cmd.index("-i")
        self.assertEqual(cmd[i - 2:i], ["-threads", "1"])
        self.assertIn("fps=1/2.000,scale=512:-1", cmd)

    def test_남는_지점이_홀수면_마지막_명령에_하나만_연다(self):
        commands = frames._seek_commands(Path("v.mp4"), Path("out"), [0.5, 1.5, 2.5], 0.0, 512)
        self.assertEqual([c.count("-i") for c in commands], [2, 1])
        self.assertIn("1:v:0", commands[0])
        self.assertNotIn("1:v:0", commands[1])


@unittest.skipUnless(HAS_FFMPEG, "ffmpeg 없음")
class VideoTest(unittest.TestCase):
    def test_키프레임이_5초마다인_영상에서_지점_이동으로_예전과_같은_장면을_뽑는다(self):
        # 운영 인스타 영상과 같은 키프레임 간격(5초)
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.mp4"
            make_video(video, 40, 150)
            times, keys = frames._frame_times(video)
            picks = frames._pick_like_fps_filter(times, 40 / 8, 8)
            self.assertTrue(frames._seek_is_cheaper(times, keys, picks))
            old = frames.extract_frames_full_decode(video, Path(tmp) / "old")
            original = frames.KEYFRAME_PICKS
            frames.KEYFRAME_PICKS = False  # T87 키프레임 구간을 끈 지점 이동 경로(#323)를 본다
            try:
                new = frames.extract_frames(video, Path(tmp) / "new")
            finally:
                frames.KEYFRAME_PICKS = original
            self.assertEqual(len(old), 8)
            self.assertEqual(len(new), 8)
            for a, b in zip(old, new):
                self.assertGreater(psnr(a, b), 35, a.name)

    def test_키프레임_구간은_그_키프레임을_구간_번호_자리에_8장_순서대로_뽑는다(self):
        # T87: 40초·5초 키프레임 → 구간 5초, 모든 구간에 키프레임(0,5,…,35). 키프레임 장면 = 같은 시각을 정확히 뽑은 장면.
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.mp4"
            make_video(video, 40, 150)
            new = frames.extract_frames(video, Path(tmp) / "new")
            self.assertEqual([p.name for p in new], [f"frame_{i:03d}.jpg" for i in range(1, 9)])
            times, _ = frames._frame_times(video)
            exact = Path(tmp) / "exact"
            exact.mkdir()
            for cmd in frames._seek_commands(video, exact, [float(k) for k in range(0, 40, 5)], times[0], 512):
                subprocess.run(cmd, check=True, capture_output=True)
            for a, b in zip(new, sorted(exact.glob("frame_*.jpg"))):
                self.assertGreater(psnr(a, b), 35, a.name)

    def test_vp9도_키프레임_구간은_그_키프레임을_뽑는다(self):
        # vp9 디코더는 -skip_frame을 무시한다 — 읽기 단계에서 버리는(-discard) 경로가 맞는 장면을 내는지.
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.webm"
            subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
                            "-i", "testsrc2=size=360x640:rate=30:duration=40", "-c:v", "libvpx-vp9", "-deadline", "realtime",
                            "-cpu-used", "8", "-g", "150", "-keyint_min", "150", "-pix_fmt", "yuv420p", str(video)], check=True)
            times, keys, codec = frames._probe_packets(video)
            self.assertEqual(codec, "vp9")
            new = frames.extract_frames(video, Path(tmp) / "new")
            exact = Path(tmp) / "exact"
            exact.mkdir()
            slots = frames._keyframe_slots(keys, times[0], 5.0, 8)
            self.assertNotIn(None, slots)
            for cmd in frames._seek_commands(video, exact, slots, times[0], 512):
                subprocess.run(cmd, check=True, capture_output=True)
            self.assertEqual(len(new), 8)
            for a, b in zip(new, sorted(exact.glob("frame_*.jpg"))):
                self.assertGreater(psnr(a, b), 35, a.name)

    def test_섞은_방식의_키프레임_없는_구간은_예전과_바이트가_같다(self):
        # 키프레임 6초마다(180) 40초 → 구간 5초 중 일부만 키프레임. 키프레임 없는 구간 사진은 예전 지점 이동과 같은 파일이어야 한다.
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.mp4"
            make_video(video, 40, 180)
            times, keys = frames._frame_times(video)
            picks = frames._pick_like_fps_filter(times, 5.0, 8)
            slots = frames._mixed_plan(times, keys, picks, times[0], 5.0, codec="h264")
            self.assertIsNotNone(slots)
            self.assertIn(None, slots)
            new = frames.extract_frames(video, Path(tmp) / "new")
            old = Path(tmp) / "old"
            old.mkdir()
            for cmd in frames._seek_commands(video, old, picks, times[0], 512):
                subprocess.run(cmd, check=True, capture_output=True)
            keyed = Path(tmp) / "keyed"
            keyed.mkdir()
            for cmd in frames._seek_commands(video, keyed, [s if s is not None else p for s, p in zip(slots, picks)],
                                             times[0], 512):
                subprocess.run(cmd, check=True, capture_output=True)
            self.assertEqual(len(new), 8)
            for k, slot in enumerate(slots):
                name = f"frame_{k + 1:03d}.jpg"
                if slot is None:
                    self.assertEqual((Path(tmp) / "new" / name).read_bytes(), (old / name).read_bytes(), name)
                else:  # 예전 방식으로 되돌아가지 않고 그 구간의 키프레임 장면을 뽑았다
                    self.assertGreater(psnr(Path(tmp) / "new" / name, keyed / name), 35, name)

    def test_키프레임_명령이_이_ffmpeg에서_되돌아가기_없이_성공한다(self):
        # 운영 ffmpeg 4.4 확인(check_ffmpeg44.sh)이 이 시험으로 "옵션을 못 알아들어 예전 방식으로 되돌아감"을 잡는다.
        with tempfile.TemporaryDirectory() as tmp:
            video = Path(tmp) / "v.mp4"
            make_video(video, 40, 150)
            out = Path(tmp) / "kf"
            out.mkdir()
            result = frames._run_keyframe_command(video, out, [0.0, 5.0, 35.0], 512, "h264")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stderr, "")
            self.assertEqual(len(list(out.glob("kf_*.jpg"))), 3)
            returned = []
            real = frames._extract_mixed

            def spy(*args, **kwargs):
                returned.append(real(*args, **kwargs))
                return returned[-1]

            with unittest.mock.patch.object(frames, "_extract_mixed", spy), \
                    unittest.mock.patch.object(frames, "extract_frames_full_decode") as full:
                frames.extract_frames(video, Path(tmp) / "new")
            self.assertEqual(len(returned), 1)
            self.assertIsNotNone(returned[0])
            self.assertEqual(len(returned[0]), 8)
            full.assert_not_called()

    def test_다시_뽑으면_이전_프레임을_지운다(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            out.mkdir()
            (out / "frame_009.jpg").write_bytes(b"old")
            video = Path(tmp) / "v.mp4"
            make_video(video, 2, 30)
            result = frames.extract_frames(video, out)
            self.assertNotIn(out / "frame_009.jpg", result)
            self.assertFalse((out / "frame_009.jpg").exists())


@unittest.skipUnless(HAS_FFMPEG, "ffmpeg 없음")
class KeyframeFallbackTest(unittest.TestCase):
    """T87 검증 지적: 섞은 방식이 실패하면(운영 ffmpeg 4.4가 옵션을 모름, 키프레임 장 수 부족, 남은 구간 지점 이동 실패)
    T87 전 방식과 같은 사진 8장이 남고, kf_*.jpg나 구간 번호로 옮긴 사진이 섞이지 않아야 한다."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.video = self.tmp / "v.mp4"
        make_video(self.video, 40, 180)  # 키프레임 6초마다 → 구간 5초 중 일부만 키프레임(섞은 방식)
        original = frames.KEYFRAME_PICKS
        frames.KEYFRAME_PICKS = False
        try:
            self.old = frames.extract_frames(self.video, self.tmp / "old")
        finally:
            frames.KEYFRAME_PICKS = original
        self.assertEqual(len(self.old), 8)

    def tearDown(self):
        self._tmp.cleanup()

    def assert_same_as_old(self, out_dir: Path):
        self.assertEqual(sorted(p.name for p in out_dir.iterdir()), [p.name for p in self.old])
        for old in self.old:
            self.assertEqual((out_dir / old.name).read_bytes(), old.read_bytes(), old.name)

    def test_키프레임_명령이_실패하면_예전_방식과_같은_사진이다(self):
        # 운영 ffmpeg 4.4가 -fps_mode를 모르던 것과 같은 상황: 인자 해석에서 실패한다.
        with unittest.mock.patch.object(frames, "KEYFRAME_SYNC_OPTIONS", [["-no_such_option_t87", "passthrough"]]), \
                unittest.mock.patch.object(frames, "_sync_index", 0):
            new = frames.extract_frames(self.video, self.tmp / "new")
        self.assertEqual(len(new), 8)
        self.assert_same_as_old(self.tmp / "new")

    def test_첫_옵션을_모르면_다음_옵션으로_키프레임_사진을_뽑는다(self):
        # 이 ffmpeg가 아는 옵션(4.4면 -vsync, 9.0이면 -fps_mode)까지 넘어가 섞은 방식을 그대로 쓴다.
        options = [["-no_such_option_t87", "passthrough"], ["-vsync", "passthrough"], ["-fps_mode", "passthrough"]]
        with unittest.mock.patch.object(frames, "KEYFRAME_SYNC_OPTIONS", options), \
                unittest.mock.patch.object(frames, "_sync_index", 0):
            new = frames.extract_frames(self.video, self.tmp / "new")
            self.assertGreaterEqual(frames._sync_index, 1)
        reference = frames.extract_frames(self.video, self.tmp / "ref")
        self.assertEqual([p.read_bytes() for p in new], [p.read_bytes() for p in reference])
        self.assertNotEqual([p.read_bytes() for p in new], [p.read_bytes() for p in self.old])

    def test_키프레임_장_수가_모자라면_예전_방식과_같은_사진이다(self):
        # 디코더가 키프레임으로 보지 않는 장면(IDR이 아닌 I 장면)이 섞인 경우: 고른 시각 중 첫 것만 나온다.
        real = frames._keyframe_command

        def short(video_path, out_dir, keyframe_times, width, codec, sync=None):
            cmd = real(video_path, out_dir, keyframe_times[:1], width, codec, sync)
            cmd[cmd.index("-frames:v") + 1] = str(len(keyframe_times))
            return cmd

        with unittest.mock.patch.object(frames, "_keyframe_command", short):
            new = frames.extract_frames(self.video, self.tmp / "new")
        self.assertEqual(len(new), 8)
        self.assert_same_as_old(self.tmp / "new")

    def test_섞은_방식의_남은_구간_지점_이동이_실패하면_예전_방식과_같은_사진이다(self):
        real = frames._run_all
        calls = []

        def fail_first(commands):
            calls.append(commands)
            return False if len(calls) == 1 else real(commands)

        with unittest.mock.patch.object(frames, "_run_all", fail_first):
            new = frames.extract_frames(self.video, self.tmp / "new")
        self.assertEqual(len(calls), 2)  # 섞은 방식 안의 지점 이동(실패) → 예전 지점 이동
        self.assertEqual(len(new), 8)
        self.assert_same_as_old(self.tmp / "new")


class EnvSwitchTest(unittest.TestCase):
    """끄기 값을 잘못 읽으면 ABBA의 '전' 회차가 T87 켠 상태가 된다 — 모듈을 새로 읽을 때의 값을 본다."""

    def module_value(self, env_value: str | None, expr: str) -> str:
        env = {k: v for k, v in os.environ.items() if not k.startswith("PIPELINE_")}
        if env_value is not None:
            env["PIPELINE_FRAME_KEYFRAMES"] = env_value
            env["PIPELINE_AUDIO_COPY"] = env_value
        return subprocess.run([sys.executable, "-c", f"import frames, run_pipeline; print(({expr}))"],
                              cwd=Path(__file__).parent, env=env, capture_output=True, text=True, check=True).stdout.strip()

    def test_0이면_끄고_없거나_다른_값이면_켠다(self):
        expr = "frames.KEYFRAME_PICKS, run_pipeline.AUDIO_COPY"
        self.assertEqual(self.module_value("0", expr), "(False, False)")
        self.assertEqual(self.module_value(" 0 ", expr), "(False, False)")
        self.assertEqual(self.module_value(None, expr), "(True, True)")
        self.assertEqual(self.module_value("1", expr), "(True, True)")


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""영상에서 균등 간격으로 프레임(JPEG)을 추출한다 (ffmpeg 필요)."""
from __future__ import annotations

import bisect
import json
import os
import subprocess
import sys
from pathlib import Path


def probe_duration(video_path: Path) -> float:
    result = subprocess.run(
        ["ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", str(video_path)],
        capture_output=True,
        text=True,
    )
    fmt = json.loads(result.stdout or "{}").get("format", {})
    return float(fmt.get("duration") or 0.0)


def _clear(out_dir: Path) -> None:
    # out_dir가 재사용되고 이번 영상이 짧아서 이전 실행보다 프레임 수가 적게
    # 나오면, 이전 영상의 뒷번호 프레임(frame_005.jpg 등)이 안 지워지고
    # 남아 다음 Gemini 호출에 섞여 들어갈 수 있음 — 매번 깨끗이 비운다.
    if out_dir.exists():
        for stale in out_dir.glob("frame_*.jpg"):
            stale.unlink()
    out_dir.mkdir(parents=True, exist_ok=True)


def extract_frames(video_path: Path, out_dir: Path, max_frames: int = 8, width: int = 512) -> list[Path]:
    """영상을 max_frames 구간으로 나눠 각 구간 가운데 바로 앞 장면을 뽑는다.

    #323: 예전(extract_frames_full_decode)은 fps 필터로 영상 전체를 디코딩해 운영(1/8 OCPU)에서 인스타 1건에
    19.6초가 걸렸다. 같은 장면을 고르되 장면 시각 목록은 압축 데이터(패킷)만 읽어 구하고, 고른 지점으로 바로
    이동(-ss)해 그 장면만 디코딩한다. 시각을 읽지 못하면 예전 방식으로 뽑는다.
    T87: 구간 안에 키프레임이 있으면 그 키프레임을 쓴다(키프레임만 푸는 실행 한 번). 없는 구간은 위 지점 이동 그대로.
    """
    duration = probe_duration(video_path) or float(max_frames)
    interval = max(duration / max_frames, 0.5)
    if duration < SEEK_MIN_DURATION:
        # 짧은 영상은 전체 디코딩도 몇 초라 지점 이동 이득이 작고, 장면 시각을 읽는 비용(운영 약 0.5초)이 더 컸다.
        return extract_frames_full_decode(video_path, out_dir, max_frames, width, interval)
    times, keyframes, codec = _probe_packets(video_path)
    if not times:
        return extract_frames_full_decode(video_path, out_dir, max_frames, width, interval)
    picks = _pick_like_fps_filter(times, interval, max_frames)
    if not picks:
        return extract_frames_full_decode(video_path, out_dir, max_frames, width, interval)
    slots = _mixed_plan(times, keyframes, picks, times[0], interval, codec=codec)
    if slots is not None:
        frames_out = _extract_mixed(video_path, out_dir, picks, slots, times[0], width, codec)
        if frames_out is not None:
            return frames_out
    if not _seek_is_cheaper(times, keyframes, picks):
        # 키프레임이 드물면(운영 인스타 영상은 5초마다) 지점마다 앞 키프레임부터 디코딩해야 해서 짧은 영상은 오히려 느렸다.
        return extract_frames_full_decode(video_path, out_dir, max_frames, width, interval)
    _clear(out_dir)
    if not _run_all(_seek_commands(video_path, out_dir, picks, times[0], width)):
        return extract_frames_full_decode(video_path, out_dir, max_frames, width, interval)
    return sorted(out_dir.glob("frame_*.jpg"))


def _run_all(commands: list[list[str]]) -> bool:
    for cmd in commands:
        result = subprocess.run(cmd, capture_output=True, text=True)
        if result.returncode != 0:
            print(f"[frames] 지점 이동 추출 실패 — 다른 방식으로 다시: {result.stderr[:200]}", file=sys.stderr)
            return False
    return True


# T87: 구간마다 그 구간 안의 키프레임을 쓸지. 끄면(0) #323 방식(구간 가운데 직전 장면)만 쓴다 — 정확도 비교(eval)·되돌리기용.
def env_on(name: str) -> bool:
    """T87 끄기 값: 없거나 0이 아니면 켜짐. 앞뒤 공백은 무시한다(ABBA 측정의 '전' 회차가 0을 넘긴다)."""
    return os.environ.get(name, "1").strip() != "0"


KEYFRAME_PICKS = env_on("PIPELINE_FRAME_KEYFRAMES")
# 키프레임 한 장을 푸는 비용을 보통 장면 몇 장으로 칠지. 키프레임은 혼자 풀리는 대신 크다(보통 장면의 몇 배) — 넉넉히 3.
KEYFRAME_DECODE_WEIGHT = 3
# 코덱별로 키프레임만 푸는 입력 옵션. 로컬 측정(T87, docs/memory-diet/09-analysis-cpu):
# - h264: 디코더가 -skip_frame nokey를 따른다. -discard nokey(읽기 단계에서 버림)는 B 장면 순서가 깨져 장면이 빠졌다.
# - vp9: 디코더가 -skip_frame을 무시해 모든 장면을 풀었다(CPU가 오히려 늘었다). -discard nokey는 맞게 동작한다.
# 재 보지 않은 코덱(av1·hevc 등)은 넣지 않는다 — 그 영상은 #323 방식 그대로.
KEYFRAME_ONLY_INPUT = {
    "h264": ["-skip_frame", "nokey"],
    "vp9": ["-discard", "nokey"],
}


def _keyframe_slots(keyframes: list[float], start: float, interval: float, count: int) -> list[float | None]:
    """구간 k = [start + k×interval, start + (k+1)×interval)마다 그 안의 키프레임 중 가운데에 가장 가까운 것(같으면 앞), 없으면 None.

    #323 방식은 구간 가운데 직전 장면을 뽑는다. 같은 구간 안의 키프레임으로 바꾸면 장면 수·구간(시간 범위)은 그대로이고
    시각만 최대 구간 절반 달라진다. 키프레임은 그 한 장만 풀면 돼서, 앞 키프레임부터 수십~수백 장 푸는 지점 이동보다 싸다.
    """
    slots: list[float | None] = []
    for k in range(count):
        lo = start + k * interval
        hi = lo + interval
        center = lo + interval / 2
        inside = [t for t in keyframes if lo <= t < hi]
        slots.append(min(inside, key=lambda t: (abs(t - center), t)) if inside else None)
    return slots


def _seek_cost(times: list[float], keyframes: list[float], picks: list[float]) -> int:
    """지점 이동으로 풀 장면 수: 고른 장면마다 바로 앞 키프레임부터 그 장면까지."""
    cost = 0
    for pick in picks:
        key = max((k for k in keyframes if k <= pick), default=times[0])
        cost += bisect.bisect_right(times, pick) - bisect.bisect_left(times, key)
    return cost


def _mixed_cost(times: list[float], keyframes: list[float], picks: list[float], slots: list[float | None]) -> float:
    """키프레임 구간은 키프레임만 푸는 한 번의 실행(마지막으로 고른 키프레임까지 모든 키프레임을 푼다), 나머지는 지점 이동."""
    chosen = [s for s in slots if s is not None]
    keyframe_pass = KEYFRAME_DECODE_WEIGHT * bisect.bisect_right(sorted(keyframes), chosen[-1]) if chosen else 0
    return keyframe_pass + _seek_cost(times, keyframes, [p for p, s in zip(picks, slots) if s is None])


def _mixed_plan(
    times: list[float], keyframes: list[float], picks: list[float], start: float, interval: float, *, codec: str | None
) -> list[float | None] | None:
    """키프레임 구간을 섞어 쓸 때의 구간별 키프레임 시각(없는 구간은 None). 이득이 없으면 None — 그때는 #323 방식 그대로."""
    if not KEYFRAME_PICKS or codec not in KEYFRAME_ONLY_INPUT or not keyframes or not picks:
        return None
    slots = _keyframe_slots(keyframes, start, interval, len(picks))
    if all(s is None for s in slots):
        return None
    cost = _mixed_cost(times, keyframes, picks, slots)
    full_cost = bisect.bisect_right(times, picks[-1])
    if cost >= _seek_cost(times, keyframes, picks) or cost >= full_cost * SEEK_MAX_COST_RATIO:
        return None
    return slots


def _extract_mixed(
    video_path: Path, out_dir: Path, picks: list[float], slots: list[float | None], start: float, width: int, codec: str
) -> list[Path] | None:
    """키프레임 구간은 키프레임만 푸는 실행 한 번으로, 나머지 구간은 #323과 같은 지점 이동 명령으로 뽑는다. 실패하면 None."""
    _clear(out_dir)
    for stale in out_dir.glob("kf_*.jpg"):
        stale.unlink()
    chosen = [(k, s) for k, s in enumerate(slots) if s is not None]
    result = _run_keyframe_command(video_path, out_dir, [s for _, s in chosen], width, codec)
    produced = sorted(out_dir.glob("kf_*.jpg"))
    if result.returncode != 0 or len(produced) != len(chosen):
        # 디코더가 키프레임으로 보지 않는 장면(예: IDR이 아닌 I 장면)이 섞이면 수가 모자란다 — 예전 방식으로.
        print(f"[frames] 키프레임 추출 {len(produced)}/{len(chosen)}장 — 예전 방식으로 다시: {result.stderr[:200]}",
              file=sys.stderr)
        for stale in produced:
            stale.unlink()
        return None
    for (k, _), path in zip(chosen, produced):
        path.replace(out_dir / f"frame_{k + 1:03d}.jpg")
    exact = [k for k, s in enumerate(slots) if s is None]
    if exact and not _run_all(_seek_commands(video_path, out_dir, [picks[k] for k in exact], start, width,
                                             slots=[k + 1 for k in exact])):
        return None
    return sorted(out_dir.glob("frame_*.jpg"))


def _keyframe_command(
    video_path: Path, out_dir: Path, keyframe_times: list[float], width: int, codec: str, sync: list[str] | None = None
) -> list[str]:
    """키프레임만 풀고(KEYFRAME_ONLY_INPUT) 고른 시각의 것만 줄여 저장한다. -copyts로 ffprobe가 준 시각 그대로 고른다
    (안 주면 ffmpeg가 파일 시작 시각을 빼서, 소리가 먼저 시작하는 영상 등에서 시각이 어긋난다). 마지막 것을 뽑으면 멈춘다.
    sync: 장면을 시각대로 내보내는 옵션(KEYFRAME_SYNC_OPTIONS 중 하나). 없으면 이 프로세스에서 지금 고른 것."""
    select = "+".join(f"lt(abs(t-{t:.6f}),0.001)" for t in keyframe_times)
    return [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-threads", "1", *KEYFRAME_ONLY_INPUT[codec], "-copyts", "-i", str(video_path),
        "-vf", f"select='{select}',scale={width}:-1",
        *(sync if sync is not None else KEYFRAME_SYNC_OPTIONS[_sync_index]), "-frames:v", str(len(keyframe_times)),
        str(out_dir / "kf_%03d.jpg"),
    ]


# 고른 장면만 시각대로(장면 복제·버림 없이) 내보내는 옵션. 이게 없으면 사진 출력은 일정 간격(cfr)이라 첫 장면이 복제된다.
# 같은 뜻의 옵션 이름이 ffmpeg 버전마다 다르다(T87 검증 지적 — -fps_mode만 쓰면 운영 4.4에서 매번 예전 방식으로 되돌아가 절감 0):
# - -vsync passthrough: 4.4(운영 Python 3.10/ffmpeg 4.4)·5.x~7.x(5.1부터 "deprecated" 경고만, -loglevel error라 안 보임).
#   ffmpeg 9.0.1(로컬 맥)에는 없다("Unrecognized option 'vsync'").
# - -fps_mode passthrough: 5.1부터.
# 운영에 맞는 -vsync를 먼저 쓰고, 그 옵션을 모르는 ffmpeg면 다음 것으로 한 번 다시 실행해 이 프로세스 동안 기억한다.
KEYFRAME_SYNC_OPTIONS = [["-vsync", "passthrough"], ["-fps_mode", "passthrough"]]
_sync_index = 0


def _run_keyframe_command(
    video_path: Path, out_dir: Path, keyframe_times: list[float], width: int, codec: str
) -> subprocess.CompletedProcess:
    """키프레임 명령을 돌린다. 옵션을 모른다는 실패(인자 해석 단계라 영상은 읽지 않음)면 다음 옵션으로 다시."""
    global _sync_index
    while True:
        sync = KEYFRAME_SYNC_OPTIONS[_sync_index]
        result = subprocess.run(_keyframe_command(video_path, out_dir, keyframe_times, width, codec, sync),
                                capture_output=True, text=True)
        unknown = result.returncode != 0 and f"Unrecognized option '{sync[0].lstrip('-')}'" in result.stderr
        if not unknown or _sync_index + 1 >= len(KEYFRAME_SYNC_OPTIONS):
            return result
        print(f"[frames] 이 ffmpeg는 {sync[0]}를 모름 — {KEYFRAME_SYNC_OPTIONS[_sync_index + 1][0]}로 다시", file=sys.stderr)
        _sync_index += 1


def _seek_commands(
    video_path: Path, out_dir: Path, picks: list[float], start: float, width: int, slots: list[int] | None = None
) -> list[list[str]]:
    """고른 지점마다 한 장씩 뽑는 ffmpeg 명령들. SEEK_INPUTS_PER_CALL개씩 한 명령에 묶는다.
    slots: 출력 번호(1부터). 없으면 1, 2, 3, … — T87 섞은 방식에서 키프레임이 없는 구간만 그 구간 번호로 뽑을 때 준다.

    #327: 8곳을 한 명령에 열면 디코더 8개가 각자 스레드를 띄워 운영(2코어)에서 ffmpeg 메모리가 72.6→217.5MiB,
    CPU도 서로 빼앗았다. 입력마다 -threads 1, 2곳씩 나누니 9.5초·80MiB로 시간·메모리 모두 줄고 결과 JPEG는 같았다.
    """
    numbers = slots if slots is not None else list(range(1, len(picks) + 1))
    commands = []
    for base in range(0, len(picks), SEEK_INPUTS_PER_CALL):
        part = picks[base:base + SEEK_INPUTS_PER_CALL]
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y"]
        for t in part:
            # 입력 앞의 -ss는 가까운 키프레임부터 디코딩해 t 이전 장면은 버린다(정확한 이동). 반올림 오차로 한 장 밀리지 않게 조금 앞에서.
            cmd += ["-threads", "1", "-ss", f"{max(t - start - 0.0005, 0):.6f}", "-i", str(video_path)]
        for i in range(len(part)):
            cmd += ["-map", f"{i}:v:0", "-frames:v", "1", "-vf", f"scale={width}:-1",
                    str(out_dir / f"frame_{numbers[base + i]:03d}.jpg")]
        commands.append(cmd)
    return commands


def _frame_times(video_path: Path) -> tuple[list[float], list[float]]:
    """첫 영상 스트림의 (모든 장면 시각, 키프레임 시각)(초). 패킷 머리만 읽고 디코딩하지 않는다."""
    times, keyframes, _ = _probe_packets(video_path)
    return times, keyframes


def _probe_packets(video_path: Path) -> tuple[list[float], list[float], str | None]:
    """(모든 장면 시각, 키프레임 시각, 코덱 이름). 같은 ffprobe 한 번에 코덱 이름(T87 키프레임 방법 고르기)도 읽는다."""
    result = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=codec_name:packet=pts_time,flags",
         "-of", "csv=p=0", str(video_path)],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        return [], [], None
    times: list[float] = []
    keyframes: list[float] = []
    codec: str | None = None
    for line in result.stdout.split():
        fields = line.split(",")
        try:
            t = float(fields[0])
        except (ValueError, IndexError):
            if len(fields) == 1 and fields[0].isalnum() and codec is None:
                codec = fields[0]  # 스트림 줄(필드 하나): "h264", "vp9" …
            continue
        times.append(t)
        if len(fields) > 1 and "K" in fields[1]:
            keyframes.append(t)
    return sorted(times), sorted(keyframes), codec


def _seek_is_cheaper(times: list[float], keyframes: list[float], picks: list[float]) -> bool:
    """디코딩할 장면 수로 비교한다. 지점 이동은 고른 장면마다 바로 앞 키프레임부터, 전체 디코딩은 마지막 고른 장면까지 다 읽는다."""
    if not keyframes:
        return False
    full_cost = bisect.bisect_right(times, picks[-1])
    return _seek_cost(times, keyframes, picks) < full_cost * SEEK_MAX_COST_RATIO


# 지점 이동은 입력을 고른 장면 수만큼 따로 열어 장면당 비용이 조금 더 든다. 운영 측정(docs/bench/frame-seek-20261104.md)에서
# 디코딩 장면 수 비율 약 0.4면 시간 약 0.55~0.6배, 1을 넘으면 더 느렸다. 이득이 확실한 0.7 미만일 때만 쓴다.
SEEK_MAX_COST_RATIO = 0.7
# 운영 19초 vp9 영상: 전체 디코딩 3.0초, 시각 읽기를 더하면 3.5초. 이보다 짧으면 시각을 읽지 않는다.
SEEK_MIN_DURATION = 20.0
# 한 ffmpeg 명령에 여는 입력 수. 운영 46초 영상: 8개 164.8MiB·9.0초, 4개 106.7MiB·9.2초, 2개 80.2MiB·9.5초(docs/bench/insta-e2e-after-frame-seek-20261104.md).
SEEK_INPUTS_PER_CALL = 2


def _pick_like_fps_filter(times: list[float], interval: float, max_frames: int) -> list[float]:
    """fps=1/interval 필터가 고르는 장면과 같게: k번째는 (k+0.5)×interval 직전의 마지막 장면.

    운영 영상 3개에서 예전 방식이 뽑은 8장을 전체 장면과 대조해 확인한 규칙이다(docs/bench/frame-seek-20261104.md).
    """
    start = times[0]
    # 영상 끝 = 마지막 장면 + 장면 하나 길이. 짧은 영상(구간 0.5초 하한)에서 끝을 넘는 구간은 예전처럼 뽑지 않는다.
    gaps = sorted(b - a for a, b in zip(times, times[1:]) if b > a)
    end = times[-1] + (gaps[len(gaps) // 2] if gaps else 0.0)
    picks: list[float] = []
    j = 0
    for k in range(max_frames):
        target = start + (k + 0.5) * interval
        if target >= end:
            break
        while j + 1 < len(times) and times[j + 1] < target:
            j += 1
        picks.append(times[j])
    return picks


def extract_frames_full_decode(
    video_path: Path, out_dir: Path, max_frames: int = 8, width: int = 512, interval: float | None = None
) -> list[Path]:
    """예전 방식(#323 전): fps 필터로 영상 전체를 디코딩한다. 지점 이동이 이득이 없을 때와 비교 측정에 쓴다.
    interval을 받으면 영상 길이를 다시 읽지 않는다."""
    _clear(out_dir)
    if interval is None:
        duration = probe_duration(video_path) or float(max_frames)
        interval = max(duration / max_frames, 0.5)

    result = subprocess.run(_full_decode_command(video_path, out_dir, max_frames, width, interval),
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit(f"ffmpeg 프레임 추출 실패: {result.stderr}")
    return sorted(out_dir.glob("frame_*.jpg"))


def _full_decode_command(video_path: Path, out_dir: Path, max_frames: int, width: int, interval: float) -> list[str]:
    """#350: 스레드 수를 정하지 않으면 ffmpeg가 코어 수만큼 디코딩 스레드를 띄운다. 운영(2 vCPU, steal 큼)에서 17초 vp9 720
    영상의 전체 디코딩이 CPU 14.7초(장면당 28ms)로, 스레드 1개인 지점 이동(장면당 16ms)보다 비쌌다.
    로컬 측정(같은 영상)에서도 스레드 1개가 CPU 0.65→0.56초로 적었다. 대신 걸린 시간은 늘 수 있다(분석은 백그라운드)."""
    return [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-threads", "1", "-i", str(video_path),
        "-vf", f"fps=1/{interval:.3f},scale={width}:-1",
        "-vframes", str(max_frames),
        str(out_dir / "frame_%03d.jpg"),
    ]

if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: frames.py <video_path> [out_dir] [max_frames]", file=sys.stderr)
        raise SystemExit(2)
    video_path = Path(sys.argv[1])
    out_dir = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("work/frames")
    max_frames = int(sys.argv[3]) if len(sys.argv) > 3 else 8
    for frame in extract_frames(video_path, out_dir, max_frames=max_frames):
        print(frame)

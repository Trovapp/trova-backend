#!/usr/bin/env python3
"""T87 분석 CPU 로컬 측정(opt-in). 외부 호출 없음 — 합성 영상(ffmpeg lavfi)만 만들어 프레임·소리 단계의 자식 CPU를 잰다.

전(before) = T87 전 방식: 프레임 #323 지점 이동/전체 디코딩, 소리 mp3 다시 인코딩.
후(after)  = 지금 코드: 구간 안 키프레임 사용(섞은 방식), AAC 그대로 옮기기.
같은 영상에서 전·후를 번갈아(ABBA…) 재고 중앙값을 낸다. 리눅스·맥 전용(resource 모듈).

사용(레포 루트): python3 docs/memory-diet/09-analysis-cpu/bench_cpu.py --reps 5 --output docs/memory-diet/09-analysis-cpu/raw/local-wsl.json
실제 영상으로 재려면 --videos <파일들>(작업 폴더 안 영상, 내려받지 않음).
"""
from __future__ import annotations

import argparse
import json
import platform
import resource
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "pipeline-test"))

import frames  # noqa: E402
import run_pipeline  # noqa: E402

# (이름, 길이 초, 크기, 코덱) — 운영 인스타 릴스처럼 30fps·키프레임 5초(150장)·장면 전환 키프레임 없음·AAC 128k 스테레오.
SYNTHETIC = [
    ("h264-540-17s", 17, "540x960", "h264"),
    ("h264-540-32s", 32, "540x960", "h264"),
    ("h264-720-46s", 46, "720x1280", "h264"),
    ("vp9-720-32s", 32, "720x1280", "vp9"),
    ("vp9-540-60s", 60, "540x960", "vp9"),
]


def make_video(path: Path, seconds: int, size: str, codec: str) -> None:
    video = (["-c:v", "libx264", "-preset", "veryfast", "-crf", "24", "-bf", "2"] if codec == "h264"
             else ["-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "1500k"])
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", f"testsrc2=size={size}:rate=30:duration={seconds},noise=alls=10:allf=t",
                    "-f", "lavfi", "-i", f"sine=frequency=330:duration={seconds}:sample_rate=44100",
                    *video, "-g", "150", "-keyint_min", "150", "-sc_threshold", "0", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-shortest", str(path)], check=True)


def child_cpu_ms() -> float:
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    return (usage.ru_utime + usage.ru_stime) * 1000


# 섞은 방식(_extract_mixed)이 불린 수·실패해 예전 방식으로 되돌아간 수. 운영 ffmpeg 4.4 확인(check_ffmpeg44.sh)에서
# "키프레임 경로가 되돌아가기 없이 쓰였나"를 본다 — 되돌아가면 후 방식도 전과 같은 CPU라 숫자만 보고는 모른다.
MIXED = {"calls": 0, "fallbacks": 0}
_real_extract_mixed = frames._extract_mixed


def _counted_extract_mixed(*args, **kwargs):
    result = _real_extract_mixed(*args, **kwargs)
    MIXED["calls"] += 1
    MIXED["fallbacks"] += result is None
    return result


frames._extract_mixed = _counted_extract_mixed


def run_variant(video: Path, work: Path, variant: str) -> dict:
    after = variant == "after"
    frames.KEYFRAME_PICKS = after
    run_pipeline.AUDIO_COPY = after
    out = {}
    mixed0 = dict(MIXED)
    cpu0, wall0 = child_cpu_ms(), time.perf_counter()
    info = run_pipeline.audio_stream(video)
    audio = run_pipeline.extract_audio_for_gemini(video, work / variant, info)
    out["audioCpuMs"] = round(child_cpu_ms() - cpu0, 1)  # ffprobe 1회 포함(전·후 같음)
    out["audioBytes"] = audio.stat().st_size
    out["audioFile"] = audio.name
    cpu1 = child_cpu_ms()
    shots = frames.extract_frames(video, work / variant / "frames", max_frames=run_pipeline.MAX_FRAMES)
    out["framesCpuMs"] = round(child_cpu_ms() - cpu1, 1)
    out["frames"] = len(shots)
    out["framesBytes"] = sum(p.stat().st_size for p in shots)
    out["totalCpuMs"] = round(child_cpu_ms() - cpu0, 1)
    out["wallMs"] = round((time.perf_counter() - wall0) * 1000, 1)
    out["keyframeCalls"] = MIXED["calls"] - mixed0["calls"]
    out["keyframeFallbacks"] = MIXED["fallbacks"] - mixed0["fallbacks"]
    return out


def mode_of(video: Path) -> dict:
    """후 방식이 어떤 구간을 키프레임으로 바꾸는지(정확도 영향 판단용)."""
    times, keys, codec = frames._probe_packets(video)
    duration = frames.probe_duration(video)
    interval = max(duration / run_pipeline.MAX_FRAMES, 0.5)
    picks = frames._pick_like_fps_filter(times, interval, run_pipeline.MAX_FRAMES)
    frames.KEYFRAME_PICKS = True
    slots = (frames._mixed_plan(times, keys, picks, times[0], interval, codec=codec)
             if duration >= frames.SEEK_MIN_DURATION else None)
    return {"codec": codec, "duration": round(duration, 2), "keyframes": len(keys), "interval": round(interval, 3),
            "beforeMode": ("full" if duration < frames.SEEK_MIN_DURATION or not frames._seek_is_cheaper(times, keys, picks)
                           else "seek"),
            "afterMode": "mixed" if slots else "unchanged",
            "keyframeSlots": None if slots is None else sum(s is not None for s in slots),
            "maxShiftSec": None if slots is None else round(max(abs(s - p) for s, p in zip(slots, picks) if s is not None), 3)}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--reps", type=int, default=5)
    ap.add_argument("--output", required=True)
    ap.add_argument("--videos", nargs="*", help="실제 영상 파일(선택). 없으면 합성 영상만")
    args = ap.parse_args()
    result = {"task": "T87", "platform": platform.platform(), "python": platform.python_version(),
              "ffmpeg": subprocess.run(["ffmpeg", "-version"], capture_output=True, text=True).stdout.splitlines()[0],
              "method": f"영상마다 전·후 각 워밍업 1 + 측정 {args.reps}회, 회차마다 순서 바꿈(짝수 전→후, 홀수 후→전), 동시 1",
              "videos": []}
    with tempfile.TemporaryDirectory(prefix="t87-bench-") as tmp:
        tmp = Path(tmp)
        videos = []
        for name, seconds, size, codec in SYNTHETIC:
            path = tmp / f"{name}.mp4"
            make_video(path, seconds, size, codec)
            videos.append((name, path))
        videos += [(Path(v).name, Path(v)) for v in args.videos or []]
        for name, path in videos:
            row = {"video": name, "bytes": path.stat().st_size, **mode_of(path), "samples": {"before": [], "after": []}}
            for variant in ("before", "after"):
                run_variant(path, tmp / "warm", variant)
            for rep in range(args.reps):
                order = ["before", "after"] if rep % 2 == 0 else ["after", "before"]
                for variant in order:
                    row["samples"][variant].append(run_variant(path, tmp / f"r{rep}", variant))
            for variant in ("before", "after"):
                for key in ("audioCpuMs", "framesCpuMs", "totalCpuMs", "wallMs"):
                    row[f"{variant}Median{key[0].upper()}{key[1:]}"] = statistics.median(
                        s[key] for s in row["samples"][variant])
            b, a = row["beforeMedianTotalCpuMs"], row["afterMedianTotalCpuMs"]
            row["totalCpuChange"] = round((a - b) / b, 3) if b else None
            row["afterKeyframeCalls"] = sum(s["keyframeCalls"] for s in row["samples"]["after"])
            row["afterKeyframeFallbacks"] = sum(s["keyframeFallbacks"] for s in row["samples"]["after"])
            print(json.dumps({k: row[k] for k in ("video", "afterMode", "keyframeSlots", "maxShiftSec",
                                                  "afterKeyframeCalls", "afterKeyframeFallbacks",
                                                  "beforeMedianFramesCpuMs", "afterMedianFramesCpuMs",
                                                  "beforeMedianAudioCpuMs", "afterMedianAudioCpuMs", "totalCpuChange")},
                             ensure_ascii=False), flush=True)
            result["videos"].append(row)
    # 이 ffmpeg에서 고른 '장면을 시각대로 내보내기' 옵션(4.4면 -vsync, 9.0이면 다시 실행 뒤 -fps_mode)
    result["keyframeSyncOption"] = frames.KEYFRAME_SYNC_OPTIONS[frames._sync_index][0]
    result["keyframeSyncRetried"] = frames._sync_index > 0
    Path(args.output).parent.mkdir(parents=True, exist_ok=True)
    Path(args.output).write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())

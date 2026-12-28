#!/usr/bin/env python3
"""check_ffmpeg44.sh가 부른다: bench_cpu.py 결과(JSON)에서 (a) 키프레임 경로가 되돌아가기 없이 쓰였는지 (b) 자식 CPU 전/후를 표로.
Python 3.10(운영·ubuntu:22.04)에서 돈다. 종료 코드: 0 = (a) 통과, 5 = 섞은 방식이 쓰이지 않았거나 되돌아감.

사용: python3 summarize_check44.py <bench.json>
"""
from __future__ import annotations

import json
import sys


def judge(videos: list[dict]) -> bool:
    """후 방식이 '섞음'인 영상마다 섞은 방식이 실제로 불렸고 한 번도 예전 방식으로 되돌아가지 않았나."""
    mixed = [v for v in videos if v.get("afterMode") == "mixed"]
    return bool(mixed) and all(v["afterKeyframeCalls"] > 0 and v["afterKeyframeFallbacks"] == 0 for v in mixed)


def render(data: dict) -> str:
    lines = [
        "# T87 ffmpeg 4.4 확인",
        "",
        f"- {data['ffmpeg']} / Python {data['python']} / {data['platform']}",
        f"- 장면을 시각대로 내보내는 옵션: `{data.get('keyframeSyncOption')}`"
        f" (다른 옵션으로 다시 실행: {data.get('keyframeSyncRetried')})",
        f"- {data['method']}",
        "",
        "| 영상 | 후 방식 | 키프레임 구간 | (a) 섞은 방식 실행/되돌아감 | 프레임 CPU 전→후 ms | 소리 CPU 전→후 ms | 합 전→후 ms | 합 변화 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for v in data["videos"]:
        change = v.get("totalCpuChange")
        lines.append(
            f"| {v['video']} | {v['afterMode']} | {v['keyframeSlots'] if v['keyframeSlots'] is not None else '-'} | "
            f"{v['afterKeyframeCalls']}/{v['afterKeyframeFallbacks']} | "
            f"{v['beforeMedianFramesCpuMs']} → {v['afterMedianFramesCpuMs']} | "
            f"{v['beforeMedianAudioCpuMs']} → {v['afterMedianAudioCpuMs']} | "
            f"{v['beforeMedianTotalCpuMs']} → {v['afterMedianTotalCpuMs']} | "
            f"{'-' if change is None else format(change * 100, '+.0f') + '%'} |")
    ok = judge(data["videos"])
    lines += ["", "(a) 판정: " + ("통과 — 키프레임 경로가 되돌아가기 없이 쓰였다" if ok
                                 else "**실패 — 섞은 방식이 쓰이지 않았거나 되돌아갔다. bench.log의 [frames] 줄 확인**")]
    return "\n".join(lines) + "\n"


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        data = json.load(f)
    sys.stdout.write(render(data))
    return 0 if judge(data["videos"]) else 5


if __name__ == "__main__":
    sys.exit(main())

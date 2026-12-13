#!/usr/bin/env bash
# T87 운영 ffmpeg 4.4 확인 — 운영과 같은 Python 3.10 / ffmpeg 4.4(ubuntu:22.04 apt)에서
#   1) pipeline-test의 프레임·소리 시험(test_frames·test_audio, 실제 ffmpeg로 만든 합성 영상)
#   2) bench_cpu.py(합성 영상, 외부 API 호출 0 — 컨테이너 준비의 apt 내려받기만 네트워크)
# 를 돌려 (a) 키프레임 경로가 되돌아가기(폴백) 없이 쓰였는지 (b) 자식 CPU 전/후를 출력한다.
# 레포는 읽기 전용으로 마운트하고, 결과는 docs/memory-diet/09-analysis-cpu/raw/<이름>/(기본 ffmpeg44)에만 쓴다.
#
# 사용(레포 어디서든, 매니저가 실행 — 작업자는 docker를 돌리지 않는다):
#   bash docs/memory-diet/09-analysis-cpu/check_ffmpeg44.sh [결과 이름] [측정 반복 수]
#   예) bash docs/memory-diet/09-analysis-cpu/check_ffmpeg44.sh ffmpeg44 3
# 환경: DOCKER_CPUS=<수>(기본 없음 = 제한 없음), IMAGE=ubuntu:22.04
# 결과 폴더가 이미 있고 비어 있지 않으면 멈춘다(덮어쓰지 않음).
set -euo pipefail

NAME="${1:-ffmpeg44}"
REPS="${2:-3}"
IMAGE="${IMAGE:-ubuntu:22.04}"
case "$NAME" in *[!a-z0-9-]*|"") echo "결과 이름은 영소문자·숫자·-만: $NAME" >&2; exit 2 ;; esac
case "$REPS" in *[!0-9]*|""|0) echo "반복 수는 1 이상 정수: $REPS" >&2; exit 2 ;; esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
OUT="$HERE/raw/$NAME"
if [ -d "$OUT" ] && [ -n "$(ls -A "$OUT")" ]; then
  echo "이미 결과가 있다: $OUT — 다른 이름을 주거나 직접 지운 뒤 다시" >&2
  exit 2
fi
mkdir -p "$OUT"
command -v docker >/dev/null || { echo "docker 없음" >&2; exit 2; }

CPU_ARGS=()
if [ -n "${DOCKER_CPUS:-}" ]; then CPU_ARGS=(--cpus "$DOCKER_CPUS"); fi

echo "[check44] 이미지 $IMAGE, 레포 $REPO(읽기 전용), 결과 $OUT, 반복 $REPS"

# 컨테이너 안에서 도는 부분. 레포에는 아무것도 쓰지 않는다(PYTHONDONTWRITEBYTECODE, 임시 파일은 /tmp, 결과는 /out).
INNER='
set -uo pipefail
export DEBIAN_FRONTEND=noninteractive PYTHONDONTWRITEBYTECODE=1 PYTHONUTF8=1 PYTHONIOENCODING=utf-8 LC_ALL=C.UTF-8
apt-get update -qq >/out/apt.log 2>&1 && apt-get install -y -qq --no-install-recommends ffmpeg python3 >>/out/apt.log 2>&1 \
  || { echo "[check44] apt 설치 실패 — /out/apt.log"; exit 3; }
{ ffmpeg -version | head -1; ffprobe -version | head -1; python3 --version; uname -m; } | tee /out/versions.txt

echo "[check44] 1) 프레임·소리 시험(test_frames test_audio)"
cd /repo/pipeline-test
python3 -m unittest -v test_frames test_audio >/out/tests.log 2>&1
TESTS=$?
tail -3 /out/tests.log
echo "tests_exit=$TESTS" >/out/tests.exit

echo "[check44] 2) bench_cpu.py(합성 영상, 반복 $REPS)"
cd /repo
python3 docs/memory-diet/09-analysis-cpu/bench_cpu.py --reps "$REPS" --output /out/bench.json >/out/bench.log 2>&1
BENCH=$?
echo "bench_exit=$BENCH" >/out/bench.exit
if [ "$BENCH" -ne 0 ]; then tail -20 /out/bench.log; exit 4; fi

python3 docs/memory-diet/09-analysis-cpu/summarize_check44.py /out/bench.json >/out/summary.md
JUDGE=$?
cat /out/summary.md
echo "[check44] 시험 exit=$TESTS, (a) 판정 exit=$JUDGE"
[ "$TESTS" -eq 0 ] && [ "$JUDGE" -eq 0 ]
'

set +e
# 빈 배열을 set -u에서 펼치면 macOS 기본 bash 3.2가 unbound로 멈춘다 — 있을 때만 펼친다.
docker run --rm ${CPU_ARGS[@]+"${CPU_ARGS[@]}"} \
  -v "$REPO:/repo:ro" -v "$OUT:/out" \
  -e REPS="$REPS" \
  "$IMAGE" bash -c "$INNER"
STATUS=$?
set -e
echo "[check44] 끝 exit=$STATUS — 결과: $OUT (versions.txt, tests.log, bench.json, bench.log, summary.md)"
exit "$STATUS"

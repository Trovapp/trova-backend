#!/usr/bin/env bash
# 서버 메모리 아끼기 9단계(T87) 영상 분석 CPU 전/후 — 07단계(T83) 실험 장치(run_t83.py·compose·관문)를 그대로 쓰고 계획 파일만 다르다.
# 같은 JAR 하나(이 브랜치 커밋, 앱 로그 '단계 CPU'가 있는 것)로, before만 PIPELINE_FRAME_KEYFRAMES=0·PIPELINE_AUDIO_COPY=0(계획 app_env_by_jar).
# 관문 장부는 이 단계 전용 폴더(09-analysis-cpu/state)를 쓰고 Gemini 전체 상한은 42다(T83 장부의 누적과 섞지 않음).
# 사용:
#   bash docs/memory-diet/09-analysis-cpu/run_t87.sh build-jar <T87 커밋>                    # → 09-analysis-cpu/state/jars/t87.jar
#   bash docs/memory-diet/09-analysis-cpu/run_t87.sh preflight                               # 읽기만(도커·비밀값 파일·장부 확인)
#   bash docs/memory-diet/09-analysis-cpu/run_t87.sh abba <JAR> [결과 이름]                   # 한국 시간 01~07시만(run_t83.py가 확인)
#   bash docs/memory-diet/09-analysis-cpu/run_t87.sh report <결과 이름>                       # run_t83 요약 + 단계 CPU 표(t87-cpu.md)
# 비밀값: 07/reproduce/secrets.env(gitignore) 또는 T83_SECRETS_FILE=<경로>. 결과: 09-analysis-cpu/raw/<결과 이름>/. 이미 있으면 멈춘다.
set -uo pipefail

MODE="${1:-}"
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' PYTHONUTF8=1 PYTHONIOENCODING=utf-8 PYTHONDONTWRITEBYTECODE=1
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
command -v cygpath >/dev/null 2>&1 && HERE="$(cygpath -m "$HERE")"
T83="$HERE/../07-memory-aware-limits/reproduce"
export T83_STATE_DIR="${T83_STATE_DIR:-$HERE/state}"
# 관문이 시작할 때 읽는 전체 상한(장부 누적 기준, 승인 범위 120을 넘길 수 없음). 4회차 × 분석 3 × 약 3회 = 36 + 여유.
# 회차 몫 15를 앞 3회차가 27회 이하로 썼으면 4회차도 시작할 수 있다(남은 몫 ≥ 15).
export GEMINI_GLOBAL_CAP="${GEMINI_GLOBAL_CAP:-42}"
PY=python3
"$PY" -c "import sys" >/dev/null 2>&1 || PY=python
RUN=("$PY" "$T83/run_t83.py")

name_ok() {
  case "$1" in *[!a-z0-9-]*|"") echo "결과 이름은 영소문자·숫자·-만: $1"; exit 2 ;; esac
}

case "$MODE" in
  build-jar)
    REF="${2:?T87 커밋}"
    bash "$T83/run_all.sh" build-jar "$REF" t87
    ;;
  preflight) "${RUN[@]}" preflight ;;
  abba)
    JAR="${2:?JAR 경로(build-jar 결과 state/jars/t87.jar)}"; NAME="${3:-abba-mac}"; name_ok "$NAME"
    "${RUN[@]}" run --plan "$HERE/plans/abba-t87-quiet.json" --jar "before=$JAR" --jar "after=$JAR" \
      --order "before after after before" --out "$HERE/raw/$NAME"
    ;;
  report)
    NAME="${2:?결과 이름}"; name_ok "$NAME"
    "${RUN[@]}" report "$HERE/raw/$NAME"
    "$PY" "$HERE/report_t87.py" "$HERE/raw/$NAME"
    ;;
  *) echo "사용: run_t87.sh build-jar <커밋> | preflight | abba <JAR> [이름] | report <이름>"; exit 2 ;;
esac

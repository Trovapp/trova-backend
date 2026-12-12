#!/usr/bin/env bash
# 서버 메모리 아끼기 8단계(T86) 사진 받기 전/후 — 07단계(T83) 실험 장치(run_t83.py·compose·관문)를 그대로 쓰고 계획 파일만 다르다.
# JAR 빌드는 07의 run_all.sh build-jar를 쓴다(state/jars/<라벨>.jar).
# 사용:
#   bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh preflight
#   bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh build-jar 4bbffd8e t86-before
#   bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh build-jar <T86 커밋> t86-after
#   bash docs/memory-diet/08-photo-fetch/run_t86.sh abba <전 JAR> <후 JAR> [결과 이름]     # 한국 시간 01~07시만(run_t83.py가 확인)
#   bash docs/memory-diet/08-photo-fetch/run_t86.sh abba3 <전 JAR> <후 JAR> [결과 이름]    # after만 앞서 받기 3장(기본 이름 abba-mac-ahead3)
#   bash docs/memory-diet/08-photo-fetch/run_t86.sh report <결과 이름>
# 결과: docs/memory-diet/08-photo-fetch/raw/<결과 이름>/. 이미 있으면 멈춘다(덮지 않음).
set -uo pipefail

MODE="${1:-}"
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' PYTHONUTF8=1 PYTHONIOENCODING=utf-8 PYTHONDONTWRITEBYTECODE=1
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
command -v cygpath >/dev/null 2>&1 && HERE="$(cygpath -m "$HERE")"
T83="$HERE/../07-memory-aware-limits/reproduce"
export T83_STATE_DIR="${T83_STATE_DIR:-$HERE/../07-memory-aware-limits/state}"
PY=python3
"$PY" -c "import sys" >/dev/null 2>&1 || PY=python
RUN=("$PY" "$T83/run_t83.py")

name_ok() {
  case "$1" in *[!a-z0-9-]*|"") echo "결과 이름은 영소문자·숫자·-만: $1"; exit 2 ;; esac
}

case "$MODE" in
  abba)
    BEFORE="${2:?전 JAR}"; AFTER="${3:?후 JAR}"; NAME="${4:-abba-mac}"; name_ok "$NAME"
    "${RUN[@]}" run --plan "$HERE/plans/abba-t86.json" --jar "before=$BEFORE" --jar "after=$AFTER" \
      --order "before after after before" --out "$HERE/raw/$NAME"
    ;;
  abba3)
    # 같은 JAR, after만 앞서 받기 3장(plans/abba-t86-ahead3.json의 app_env_by_jar). 07 compose.yml이 APP_PHOTOS_KAKAO_FETCH_AHEAD를 넘긴다.
    BEFORE="${2:?전 JAR}"; AFTER="${3:?후 JAR}"; NAME="${4:-abba-mac-ahead3}"; name_ok "$NAME"
    "${RUN[@]}" run --plan "$HERE/plans/abba-t86-ahead3.json" --jar "before=$BEFORE" --jar "after=$AFTER" \
      --order "before after after before" --out "$HERE/raw/$NAME"
    ;;
  report) NAME="${2:?결과 이름}"; name_ok "$NAME"; "${RUN[@]}" report "$HERE/raw/$NAME" ;;
  *) echo "사용: run_t86.sh abba|abba3 <전 JAR> <후 JAR> [이름] | report <이름>"; exit 2 ;;
esac

#!/usr/bin/env bash
# 서버 메모리 아끼기 7단계(T83) 본 실험 — 윈도우 Docker Desktop(WSL2) Git Bash에서(맥·리눅스 bash도 됨).
# 실제 일은 run_t83.py가 한다. 이 파일은 경로·인코딩 환경(앞 단계와 같은 MSYS_NO_PATHCONV·PYTHONUTF8)과 JAR 빌드만 맡는다.
# 사용:
#   bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh preflight                      # 읽기만
#   bash .../run_all.sh build-jar <커밋> <라벨>                                                     # 그 커밋 소스만 꺼내 JAR → state/jars/<라벨>.jar
#   bash .../run_all.sh smoke <JAR>                                                                # 분석 없음, Gemini·Google 0 확인
#   bash .../run_all.sh limit <JAR> [결과 이름]                                                      # 한계 찾기(한국 시간 01~07시만)
#   bash .../run_all.sh abba <전 JAR> <후 JAR> [결과 이름]                                            # 전/후 ABBA(01~07시만)
#   bash .../run_all.sh abba2 <전 JAR> <후 JAR> [결과 이름]                                           # ABBA 2차: 사진 4곳 동시, 분석 없음
#   bash .../run_all.sh report <결과 이름>  |  down
# 결과: docs/memory-diet/07-memory-aware-limits/raw/<결과 이름>/(results.json·summary.md). 이미 있으면 멈춘다(덮지 않음).
# 이 프로젝트(trova-memdiet-t83) 밖의 컨테이너·볼륨, 운영 서버·운영/개발 DB는 건드리지 않는다.
set -uo pipefail

MODE="${1:-}"
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' PYTHONUTF8=1 PYTHONIOENCODING=utf-8 PYTHONDONTWRITEBYTECODE=1
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
command -v cygpath >/dev/null 2>&1 && HERE="$(cygpath -m "$HERE")"
REPO="$(cd "$HERE/../../../.." && pwd)"
command -v cygpath >/dev/null 2>&1 && REPO="$(cygpath -m "$REPO")"
BASE="$REPO/docs/memory-diet/07-memory-aware-limits"
export T83_STATE_DIR="${T83_STATE_DIR:-$BASE/state}"
PY=python3
"$PY" -c "import sys" >/dev/null 2>&1 || PY=python
RUN=("$PY" "$HERE/run_t83.py")

name_ok() {
  case "$1" in *[!a-z0-9-]*|"") echo "결과 이름은 영소문자·숫자·-만: $1"; exit 2 ;; esac
}

case "$MODE" in
  preflight) "${RUN[@]}" preflight ;;
  build-jar)
    REF="${2:?커밋}"; LABEL="${3:?라벨}"; name_ok "$LABEL"
    git -C "$REPO" rev-parse --verify -q "$REF^{commit}" >/dev/null || { echo "커밋을 찾지 못함: $REF"; exit 2; }
    WORK="$(mktemp -d)"
    mkdir -p "$T83_STATE_DIR/jars"
    git -C "$REPO" -c core.autocrlf=false archive --format=tar "$REF" | tar -x -C "$WORK" || exit 3
    (cd "$WORK" && bash ./gradlew --no-daemon --max-workers=2 -q bootJar) || { rm -rf "$WORK"; echo "JAR 빌드 실패"; exit 3; }
    cp "$WORK/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$T83_STATE_DIR/jars/$LABEL.jar"
    echo "$LABEL $(git -C "$REPO" rev-parse "$REF") sha256:$(sha256sum "$T83_STATE_DIR/jars/$LABEL.jar" | cut -c1-16)" | tee -a "$T83_STATE_DIR/jars/jars.txt"
    rm -rf "$WORK"
    ;;
  smoke)
    JAR="${2:?JAR 경로}"
    "${RUN[@]}" smoke --jar "before=$JAR" --out "$BASE/raw/smoke-$(date +%Y%m%d-%H%M%S)"
    ;;
  limit)
    JAR="${2:?JAR 경로}"; NAME="${3:-limit}"; name_ok "$NAME"
    "${RUN[@]}" run --plan plans/limit.json --jar "before=$JAR" --order before --out "$BASE/raw/$NAME"
    ;;
  abba)
    BEFORE="${2:?전 JAR}"; AFTER="${3:?후 JAR}"; NAME="${4:-abba}"; name_ok "$NAME"
    "${RUN[@]}" run --plan plans/abba.json --jar "before=$BEFORE" --jar "after=$AFTER" --order "before after after before" --out "$BASE/raw/$NAME"
    ;;
  abba2)
    BEFORE="${2:?전 JAR}"; AFTER="${3:?후 JAR}"; NAME="${4:-abba2}"; name_ok "$NAME"
    "${RUN[@]}" run --plan plans/abba2.json --jar "before=$BEFORE" --jar "after=$AFTER" --order "before after after before" --out "$BASE/raw/$NAME"
    ;;
  report) NAME="${2:?결과 이름}"; name_ok "$NAME"; "${RUN[@]}" report "$BASE/raw/$NAME" ;;
  down) "${RUN[@]}" down ;;
  *) echo "사용: run_all.sh preflight | build-jar <커밋> <라벨> | smoke <JAR> | limit <JAR> [이름] | abba|abba2 <전 JAR> <후 JAR> [이름] | report <이름> | down"; exit 2 ;;
esac

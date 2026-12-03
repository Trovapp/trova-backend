#!/usr/bin/env bash
# 서버 메모리 아끼기 2단계(T57, #594) — DB 연결·요청 처리 풀 조정의 복제 전후 비교 전체를 사람 입력 없이 한 번에 돈다.
#   JAR 두 개 빌드(before = 3단계 브랜치 BEFORE_REF, after = 지금 HEAD) → 이미지 → 가짜 서버 인증서·토큰
#   → (JAR, 설정) 회차 ABBA → 표·SVG 차트(report_heavy.py) → Chrome으로 PNG(제한 시간) → 내림
# 3단계 run_all.sh를 복사했고, 조건(0.125 CPU, THP 끔, 상한 764m, 가짜 외부 API, 사용자 흐름 부하 10·25·50·100명)은 같다.
# 3단계와 바꾼 점: 경로(02-pools)·프로젝트(t57)·before 기준(3단계 브랜치), 묶음 셋(전·후A·후B, c5)과 회차 순서(아래 ORDER).
# 후A·후B는 같은 after JAR이고 스레드 상한만 configs/*.env의 SERVER_TOMCAT_THREADS_MAX로 바꾼다(이미지 재빌드 없음).
# 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다. 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만 연다.
# 이 스크립트는 compose 프로젝트 trova-memdiet-t57만 다룬다. 포트가 3단계(t56)·1단계(t55)·0단계(587)와 같아 동시에 돌 수 없다(사용 중이면 멈춘다).
# 시간 상한: LIMIT_MIN(기본 175분). 회차 하나 약 13~19분(모든 단계를 돌면 길다).
# 회차 순서(ORDER 기본값): 전 후A 후B | 후B 후A 전 (모두 c5, 6회 약 2시간)
#   남은 시간이 회차 하나 + 정리 몫보다 적으면 그 회차는 건너뛰고 skipped.txt에 기록한다.
# 사용: bash docs/memory-diet/02-pools/reproduce/run_all.sh
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
BASE="$REPO/docs/memory-diet/02-pools"
RAW="$BASE/raw/replica"
PROJECT=trova-memdiet-t57
COMPOSE=(docker compose -f "$HERE/compose.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-175}"
# 3단계 브랜치(fix/#593-heavy-path-limits)의 검수 반영 커밋(사진 뒤채움 대기열 포함) — 이 브랜치가 그 위에 쌓였다.
BEFORE_REF="${BEFORE_REF:-33353f9f}"
START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))
RUN_MIN=19
export APP_MEMORY="${APP_MEMORY:-764m}"
export THP_MODE="${THP_MODE:-off}"
export FAKE_IMAGE_KIB="${FAKE_IMAGE_KIB:-600}"

WORK="$(mktemp -d /private/tmp/trova-memdiet-t57.XXXXXX)"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused" JAR_DIR="$WORK/jars"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR" "$JAR_DIR"
chmod 700 "$WORK" "$CERT_DIR" "$PRIVATE_DIR"
export APP_EXTRA_ENV="$HERE/configs/c1-base.env"
export APP_JAR=after

# 이전 시도가 있으면 지우지 않고 옮겨 둔다(실패 이력도 남긴다).
if [ -d "$RAW" ]; then
  mkdir -p "$BASE/raw/replica-attempts"
  mv "$RAW" "$BASE/raw/replica-attempts/$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$RAW"
LOG="$RAW/run_all.log"
exec > >(tee -a "$LOG") 2>&1

say() { echo "$(date +%H:%M:%S) [run_all] $*"; }

cleanup() {
  say "정리: 프로젝트 $PROJECT 내림, 임시 폴더·before 작업 폴더 삭제"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans >/dev/null 2>&1
  git -C "$REPO" worktree remove --force "$WORK/before-src" >/dev/null 2>&1
  rm -rf "$WORK"
  [ -n "${WATCHDOG:-}" ] && kill "$WATCHDOG" 2>/dev/null
}
trap cleanup EXIT
# 다른 단계 하네스(03-heavy-limits 등)의 run_heavy.py는 건드리지 않게 이 폴더 경로로만 찾는다.
trap 'say "중단 신호"; pkill -TERM -f "02-pools/reproduce/run_heavy.py" 2>/dev/null; exit 130' INT TERM

# 시간 상한 감시(10초마다 본 스크립트가 살아 있는지 보고, 끝났으면 조용히 나간다).
MAIN_PID=$$
WATCH_END=$((START + LIMIT_MIN * 60))
(
  while [ "$(date +%s)" -lt "$WATCH_END" ]; do
    sleep 10
    kill -0 "$MAIN_PID" 2>/dev/null || exit 0
  done
  echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"
  pkill -TERM -f "02-pools/reproduce/run_heavy.py"
  kill -TERM "$MAIN_PID"
) &
WATCHDOG=$!

AFTER_HEAD="$(git -C "$REPO" rev-parse --short HEAD)"
say "시작: after HEAD $AFTER_HEAD, before $BEFORE_REF, 상한 ${LIMIT_MIN}분, 앱 메모리 ${APP_MEMORY}, THP ${THP_MODE}"
if [ -n "$(git -C "$REPO" status --porcelain -- src build.gradle settings.gradle)" ]; then
  say "주의: src·gradle 파일에 커밋 안 된 변경이 있다 — after JAR에 들어간다(git status 참고)"
fi

# 0. 사전 확인
docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
for port in 19196 19197; do
  if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then say "포트 $port 사용 중 — 멈춤"; exit 2; fi
done

# 1. JAR 두 개·이미지
say "after JAR 빌드(HEAD $AFTER_HEAD)"
(cd "$REPO" && ./gradlew --no-daemon --max-workers=2 -q bootJar) || { say "after JAR 빌드 실패"; exit 3; }
cp "$REPO/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$JAR_DIR/after.jar"
echo "after $AFTER_HEAD sha256:$(shasum -a 256 "$JAR_DIR/after.jar" | cut -c1-16)" > "$JAR_DIR/after.txt"

say "before JAR 빌드($BEFORE_REF, 임시 작업 폴더)"
git -C "$REPO" worktree add --detach "$WORK/before-src" "$BEFORE_REF" >/dev/null 2>&1 || { say "before 작업 폴더 만들기 실패"; exit 3; }
(cd "$WORK/before-src" && ./gradlew --no-daemon --max-workers=2 -q bootJar) || { say "before JAR 빌드 실패"; exit 3; }
cp "$WORK/before-src/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$JAR_DIR/before.jar"
echo "before $(git -C "$WORK/before-src" rev-parse --short HEAD) sha256:$(shasum -a 256 "$JAR_DIR/before.jar" | cut -c1-16)" > "$JAR_DIR/before.txt"
git -C "$REPO" worktree remove --force "$WORK/before-src" >/dev/null 2>&1
cat "$JAR_DIR/before.txt" "$JAR_DIR/after.txt" | tee "$RAW/jars.txt"

say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }

# 2. 가짜 서버 인증서(복제 전용, 3일짜리, 끝나면 임시 폴더와 함께 삭제)·격리 토큰
cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-t57
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
chmod 644 "$CERT_DIR/fake.key" "$CERT_DIR/fake.pem"
docker run --rm -v "$CERT_DIR:/certs" trova-memdiet-t57-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
python3 "$REPO/docs/memory-diet/00-baseline/reproduce/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

# 3. 회차
FAILED=0
SKIPPED=""
run_rep() {  # JAR, 설정 이름, 회차
  local jar="$1" cfg="$2" rep="$3" dir="$RAW/run-$1-$2-$3"
  say "회차 $jar-$cfg-$rep 시작 ($(tr '\n' ' ' < "$HERE/configs/$cfg.env"))"
  APP_EXTRA_ENV="$HERE/configs/$cfg.env" python3 "$HERE/run_heavy.py" --jar "$jar" --config "$cfg" --rep "$rep" --out "$dir" --deadline "$DEADLINE" || FAILED=1
  grep -q '"error"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
}
fits() {  # 남은 시간이 회차 하나 + 정리 몫(10분)보다 많은가
  [ $(( $(date +%s) + (RUN_MIN + 10) * 60 )) -le $((START + LIMIT_MIN * 60)) ]
}
# 묶음 셋(사용자 결정 2026-12-03: 스레드 40이 실제로 도움이 되는지 따로 본다):
#   before:c5-c1only       = 변경 전(3단계 브랜치, 대기 30초·스레드 200)
#   after:c5-c1only-t200   = 후A(대기 3초 + 503만, 스레드는 환경 변수로 기본값 200)
#   after:c5-c1only        = 후B(대기 3초 + 503 + 스레드 40)
# 순서는 앞뒤를 뒤집어 두 번(ABC CBA) — 시간에 따른 흔들림이 한쪽에 몰리지 않게. c1은 기본에서 뺐다(ORDER로 더할 수 있다).
for item in ${ORDER:-before:c5-c1only:1 after:c5-c1only-t200:1 after:c5-c1only:1 after:c5-c1only:2 after:c5-c1only-t200:2 before:c5-c1only:2}; do
  jar="${item%%:*}"; rest="${item#*:}"; cfg="${rest%%:*}"; rep="${rest##*:}"
  if fits; then
    run_rep "$jar" "$cfg" "$rep"
  else
    say "시간 부족으로 건너뜀: $jar-$cfg-$rep"
    SKIPPED="$SKIPPED $jar-$cfg-$rep"
  fi
done
echo "$SKIPPED" > "$RAW/skipped.txt"

# 4. 표·차트 — 표준 라이브러리로 SVG, 헤드리스 Chrome으로 PNG(설치 없음).
say "표·차트 생성"
python3 "$HERE/report_heavy.py" || FAILED=1
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
# 헤드리스 Chrome은 가끔 끝나지 않는다(0·1단계). 맥에는 timeout이 없어서, 초가 지나면 그 프로필의 Chrome을 모두 끈다.
chrome_shot() {  # 제한 초, 프로필 폴더, 나머지는 Chrome 인자
  local secs="$1" profile="$2"
  shift 2
  "$CHROME" --headless=new --disable-gpu --no-first-run --user-data-dir="$profile" "$@" </dev/null >/dev/null 2>&1 &
  local pid=$!
  (
    i=0
    while [ "$i" -lt "$secs" ]; do
      sleep 1
      kill -0 "$pid" 2>/dev/null || exit 0
      i=$((i + 1))
    done
    pkill -9 -f "user-data-dir=$profile" 2>/dev/null
  ) &
  local killer=$!
  wait "$pid"
  local rc=$?
  wait "$killer" 2>/dev/null
  return $rc
}
if [ -x "$CHROME" ] && [ -f "$BASE/img/charts.txt" ]; then
  while read -r name w h; do
    [ -f "$BASE/img/$name.svg" ] || continue
    chrome_shot 60 "$WORK/chrome-svg-$name" --hide-scrollbars --force-device-scale-factor=2 --window-size="$w,$h" \
      --screenshot="$BASE/img/$name.png" "file://$BASE/img/$name.svg" \
      && say "차트 PNG: img/$name.png" || say "차트 PNG 실패 또는 60초 초과: $name (SVG는 남음)"
  done < "$BASE/img/charts.txt"
else
  say "Chrome이 없거나 차트 목록이 없음 — SVG만 남김"
fi

END=$(date +%s)
printf '{"started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "skipped": "%s", "after_head": "%s", "before_ref": "%s", "app_memory": "%s", "thp_mode": "%s"}\n' \
  "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$SKIPPED" "$AFTER_HEAD" "$BEFORE_REF" "$APP_MEMORY" "$THP_MODE" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED, 건너뜀:${SKIPPED:- 없음}. 로그 $LOG"
exit $FAILED

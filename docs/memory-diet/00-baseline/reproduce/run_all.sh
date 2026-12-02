#!/usr/bin/env bash
# 서버 메모리 아끼기 0단계(#587) 복제 측정 전체를 사람 입력 없이 한 번에 돈다.
#   빌드(JAR·이미지) → 가짜 서버 인증서 → 보정 2회 → 상한 계산(calib_limit.py) → 본 측정(run_memdiet.py) → 표·SVG 차트(report_memdiet.py)
#   → Chrome으로 PNG → 관리자 대시보드 캡처 → 내림
# 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다. 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만 연다.
# 다른 compose 프로젝트(trova-grafana, trova-prometheus 등)는 건드리지 않는다 — 이 스크립트는 프로젝트 trova-memdiet-587만 다룬다.
# 시간 상한: LIMIT_MIN(기본 150분). 넘으면 감시 프로세스가 멈추고 내린다. 예상 소요 약 75~105분(보정 2 + 본 측정 3, 대체 1).
# 사용: bash docs/memory-diet/00-baseline/reproduce/run_all.sh
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
BASE="$REPO/docs/memory-diet/00-baseline"
RAW="$BASE/raw/replica"
PROJECT=trova-memdiet-587
COMPOSE=(docker compose -f "$HERE/compose.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-150}"
START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))

WORK="$(mktemp -d /private/tmp/trova-memdiet-587.XXXXXX)"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR"
chmod 700 "$WORK" "$CERT_DIR" "$PRIVATE_DIR"
# 앱에 더할 환경 파일. 보통은 빈 파일(운영처럼 glibc 기본값), 아레나 비교 보정 회차만 MALLOC_ARENA_MAX=2.
: > "$WORK/env-none"
echo "MALLOC_ARENA_MAX=2" > "$WORK/env-arena2"
export APP_EXTRA_ENV="$WORK/env-none"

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
  say "정리: 프로젝트 $PROJECT 내림, 임시 폴더 삭제"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans >/dev/null 2>&1
  rm -rf "$WORK"
  [ -n "${WATCHDOG:-}" ] && kill "$WATCHDOG" 2>/dev/null
}
trap cleanup EXIT
trap 'say "중단 신호"; pkill -TERM -f "reproduce/run_memdiet.py" 2>/dev/null; exit 130' INT TERM

# 시간 상한 감시. 10초마다 본 스크립트가 살아 있는지 보고, 끝났으면 조용히 나간다.
# (첫 실행에서는 sleep 하나로 기다려서, 스크립트가 끝난 뒤에도 남아 한 시간 뒤 이미 없는 PID에 kill을 보냈다.)
MAIN_PID=$$
WATCH_END=$((START + LIMIT_MIN * 60))
(
  while [ "$(date +%s)" -lt "$WATCH_END" ]; do
    sleep 10
    kill -0 "$MAIN_PID" 2>/dev/null || exit 0
  done
  echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"
  pkill -TERM -f "reproduce/run_memdiet.py"
  kill -TERM "$MAIN_PID"
) &
WATCHDOG=$!

say "시작: HEAD $(git -C "$REPO" rev-parse --short HEAD), 상한 ${LIMIT_MIN}분"

# 0. 사전 확인
docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
for port in 19196 19197; do
  if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then say "포트 $port 사용 중 — 멈춤"; exit 2; fi
done
# 측정·표·차트 모두 표준 라이브러리만 쓰므로 python3.
PY_RUN=python3

# 1. JAR·이미지
say "JAR 빌드"
(cd "$REPO" && ./gradlew --no-daemon --max-workers=2 -q bootJar) || { say "JAR 빌드 실패"; exit 3; }
ls -l "$REPO/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" || exit 3
shasum -a 256 "$REPO/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" | cut -c1-16 > "$RAW/jar-sha256-prefix.txt"
say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }

# 2. 가짜 서버 인증서(복제 전용, 3일짜리, 끝나면 임시 폴더와 함께 삭제)
cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-587
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
chmod 644 "$CERT_DIR/fake.key" "$CERT_DIR/fake.pem"
docker run --rm -v "$CERT_DIR:/certs" trova-memdiet-587-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
"$PY_RUN" "$HERE/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

# 3. 회차
#   (가) 보정 2회: 상한 1200MiB(죽지 않게), 무거운 일 없는 예열만. 복제 RSS가 운영보다 왜·얼마나 큰지 잰다.
#       calib-default = 운영과 같은 glibc 기본값, calib-arena2 = MALLOC_ARENA_MAX=2(아레나 탓인지 가림, 1단계 후보 근거도 됨).
#   (나) 본 측정 2회: 상한 = 659 + (복제 RSS - 운영 RSS 525.5)(calib_limit.py — 세 번째 실행은 538로 잘못 넣어 752MiB, 바른 값은 약 764MiB), 사진 600KiB, 예열 light, 단계 full.
#   (다) 큰 사진 1회: 3200KiB(앱 상한 4MiB 안), 예열에 사진만 더함(photo) — 첫 실행에서 사진으로 죽은 조건을 추이와 함께 다시 본다.
#   (라) 본 측정 두 번 모두 첫 단계도 못 버티면: 조회·메모만(light) 단계 부하로 최소 기준값을 확보한다.
FAILED=0
run_rep() {  # 시나리오 이름, 회차, 사진 KiB, 나머지는 run_memdiet.py 인자
  local name="$1" rep="$2" kib="$3" dir="$RAW/run-$1-$2"
  shift 3
  say "회차 $name-$rep 시작(사진 ${kib}KiB, 상한 ${APP_MEMORY:-659m}, $*)"
  APP_MEMORY="${APP_MEMORY:-659m}" APP_EXTRA_ENV="$APP_EXTRA_ENV" FAKE_IMAGE_KIB="$kib" "$PY_RUN" "$HERE/run_memdiet.py" --scenario "$name" --rep "$rep" --out "$dir" --deadline "$DEADLINE" "$@" || FAILED=1
  grep -q '"error"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
}
APP_MEMORY=1200m run_rep calib-default 1 600 --calibrate --warmup-mix light
APP_MEMORY=1200m APP_EXTRA_ENV="$WORK/env-arena2" run_rep calib-arena2 1 600 --calibrate --warmup-mix light

LIMIT_MIB="$("$PY_RUN" "$HERE/calib_limit.py" "$RAW/run-calib-default-1")"
case "$LIMIT_MIB" in ''|*[!0-9]*) say "보정 상한 계산 실패 — 659MiB로 진행"; LIMIT_MIB=659; FAILED=1 ;; esac
export APP_MEMORY="${LIMIT_MIB}m"
say "복제 앱 상한 ${APP_MEMORY} ($(cat "$RAW/run-calib-default-1/calib-limit.json" 2>/dev/null | grep '"reason"'))"

run_rep main 1 600 --warmup-mix light --stage-mix full
run_rep main 2 600 --warmup-mix light --stage-mix full
run_rep bigphoto 1 3200 --warmup-mix photo --stage-mix full
if ! grep -q '"app_running": true' "$RAW/run-main-1/stages.json" 2>/dev/null \
   && ! grep -q '"app_running": true' "$RAW/run-main-2/stages.json" 2>/dev/null; then
  say "본 측정이 첫 단계도 못 버팀 — 조회·메모만 단계 부하(대체 회차)"
  run_rep light 1 600 --warmup-mix light --stage-mix light
fi

# 4. 표·차트 — 표준 라이브러리로 SVG를 그리고, 헤드리스 Chrome으로 PNG를 만든다(설치 없음).
#    (/private/tmp의 matplotlib venv는 2026-12-02에 __init__.py가 정리돼 쓸 수 없었다.)
say "표·차트 생성"
python3 "$HERE/report_memdiet.py" || FAILED=1
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
# 헤드리스 Chrome은 가끔 끝나지 않는다(세 번째 실행에서 SVG 변환 중, 앞 실행들은 관리자 캡처에서 몇 시간 멈춤).
# 맥에는 timeout 명령이 없어서, 초가 지나면 그 프로필(user-data-dir)을 쓰는 Chrome 프로세스를 모두 끈다.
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

# 5. 로컬 관리자 대시보드(서버·AI 화면) 캡처 — 꺼져 있으면 생략하고 기록
if curl -s -m 5 -o /dev/null http://127.0.0.1:4317/ && [ -x "$CHROME" ]; then
  chrome_shot 90 "$WORK/chrome-admin" --window-size=1440,2400 --virtual-time-budget=20000 \
    --screenshot="$BASE/img/local-admin-server.png" "http://127.0.0.1:4317/#/server" \
    && say "관리자 대시보드 캡처 저장" || say "관리자 대시보드 캡처 실패 또는 90초 초과"
else
  say "관리자 대시보드(127.0.0.1:4317)가 꺼져 있어 캡처 생략" | tee "$RAW/admin-capture-skipped.txt"
fi

END=$(date +%s)
printf '{"started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "head": "%s"}\n' \
  "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$(git -C "$REPO" rev-parse --short HEAD)" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED. 로그 $LOG"
exit $FAILED

#!/usr/bin/env bash
# 서버 메모리 아끼기 1단계(T55) 복제 비교 전체를 사람 입력 없이 한 번에 돈다.
#   빌드(JAR·이미지) → 가짜 서버 인증서·토큰 → 설정별 회차(ABBA) → 표·SVG 차트(report_jvmflags.py) → Chrome으로 PNG(제한 시간) → 내림
# 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다. 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만 연다.
# 이 스크립트는 compose 프로젝트 trova-memdiet-t55만 다룬다(0단계 trova-memdiet-587이 떠 있으면 포트가 겹쳐 멈춘다).
# 시간 상한: LIMIT_MIN(기본 180분). 회차 하나 약 18~19분(사진 경로 예열 90초 추가).
# 두 번째 실행(ORDER 기본값): 첫 실행에서 다섯 설정의 예열 뒤 메모리는 쟀다. 부하 비교는 c1·c4·c5 세 설정만 ABBA로 돈다(매니저 지시).
#   c1 c4 c5 | c5 c4 c1 — 두 번째 실행 실제 99분(처음 어림은 약 115분). 다른 순서는 ORDER="c1-base:1 c2-arena2:1 ..."로 준다.
#   남은 시간이 회차 하나 + 정리 몫(약 29분)보다 적으면 그 회차는 건너뛰고 skipped.txt에 기록한다.
# 사용: bash docs/memory-diet/01-jvm-flags/reproduce/run_all.sh
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
BASE="$REPO/docs/memory-diet/01-jvm-flags"
RAW="$BASE/raw/replica"
PROJECT=trova-memdiet-t55
COMPOSE=(docker compose -f "$HERE/compose.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-180}"
START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))
RUN_MIN=19
# 상한은 0단계 재검수에서 바로잡은 값: 659 + (복제 630.6 − 운영 525.5 = 105.1) ≈ 764MiB. 기준 회차도 같은 상한으로 다시 잰다.
export APP_MEMORY="${APP_MEMORY:-764m}"
# 운영과 같은 THP 조건(java에만 THP 끔). 0단계 조건(THP always)과 비교하려면 THP_MODE=always.
export THP_MODE="${THP_MODE:-off}"
export FAKE_IMAGE_KIB="${FAKE_IMAGE_KIB:-600}"

WORK="$(mktemp -d /private/tmp/trova-memdiet-t55.XXXXXX)"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR"
chmod 700 "$WORK" "$CERT_DIR" "$PRIVATE_DIR"
export APP_EXTRA_ENV="$HERE/configs/c1-base.env"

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
trap 'say "중단 신호"; pkill -TERM -f "reproduce/run_jvmflags.py" 2>/dev/null; exit 130' INT TERM

# 시간 상한 감시(10초마다 본 스크립트가 살아 있는지 보고, 끝났으면 조용히 나간다).
MAIN_PID=$$
WATCH_END=$((START + LIMIT_MIN * 60))
(
  while [ "$(date +%s)" -lt "$WATCH_END" ]; do
    sleep 10
    kill -0 "$MAIN_PID" 2>/dev/null || exit 0
  done
  echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"
  pkill -TERM -f "reproduce/run_jvmflags.py"
  kill -TERM "$MAIN_PID"
) &
WATCHDOG=$!

say "시작: HEAD $(git -C "$REPO" rev-parse --short HEAD), 상한 ${LIMIT_MIN}분, 앱 메모리 ${APP_MEMORY}, THP ${THP_MODE}"

# 0. 사전 확인
docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
for port in 19196 19197; do
  if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then say "포트 $port 사용 중 — 멈춤"; exit 2; fi
done

# 1. JAR·이미지
say "JAR 빌드"
(cd "$REPO" && ./gradlew --no-daemon --max-workers=2 -q bootJar) || { say "JAR 빌드 실패"; exit 3; }
shasum -a 256 "$REPO/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" | cut -c1-16 > "$RAW/jar-sha256-prefix.txt"
say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }

# 2. 가짜 서버 인증서(복제 전용, 3일짜리, 끝나면 임시 폴더와 함께 삭제)·격리 토큰
cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-t55
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
chmod 644 "$CERT_DIR/fake.key" "$CERT_DIR/fake.pem"
docker run --rm -v "$CERT_DIR:/certs" trova-memdiet-t55-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
python3 "$REPO/docs/memory-diet/00-baseline/reproduce/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

# 3. 회차
FAILED=0
SKIPPED=""
run_rep() {  # 설정 이름, 회차
  local cfg="$1" rep="$2" dir="$RAW/run-$1-$2"
  say "회차 $cfg-$rep 시작 ($(tr '\n' ' ' < "$HERE/configs/$cfg.env"))"
  APP_EXTRA_ENV="$HERE/configs/$cfg.env" python3 "$HERE/run_jvmflags.py" --config "$cfg" --rep "$rep" --out "$dir" --deadline "$DEADLINE" || FAILED=1
  grep -q '"error"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
}
fits() {  # 남은 시간이 회차 하나 + 정리 몫(10분)보다 많은가
  [ $(( $(date +%s) + (RUN_MIN + 10) * 60 )) -le $((START + LIMIT_MIN * 60)) ]
}
for item in ${ORDER:-c1-base:1 c4-caps:1 c5-c1only:1 c5-c1only:2 c4-caps:2 c1-base:2}; do
  cfg="${item%%:*}"; rep="${item##*:}"
  if fits; then
    run_rep "$cfg" "$rep"
  else
    say "시간 부족으로 건너뜀: $cfg-$rep"
    SKIPPED="$SKIPPED $cfg-$rep"
  fi
done
echo "$SKIPPED" > "$RAW/skipped.txt"

# 4. 표·차트 — 표준 라이브러리로 SVG, 헤드리스 Chrome으로 PNG(설치 없음).
say "표·차트 생성"
python3 "$HERE/report_jvmflags.py" || FAILED=1
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
# 헤드리스 Chrome은 가끔 끝나지 않는다(0단계에서 몇 시간 멈춤). 맥에는 timeout이 없어서, 초가 지나면 그 프로필의 Chrome을 모두 끈다.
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
printf '{"started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "skipped": "%s", "head": "%s", "app_memory": "%s", "thp_mode": "%s"}\n' \
  "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$SKIPPED" "$(git -C "$REPO" rev-parse --short HEAD)" "$APP_MEMORY" "$THP_MODE" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED, 건너뜀:${SKIPPED:- 없음}. 로그 $LOG"
exit $FAILED

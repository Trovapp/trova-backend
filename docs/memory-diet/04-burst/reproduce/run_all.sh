#!/usr/bin/env bash
# 서버 메모리 아끼기 4단계(T59, #599) 복제 측정을 사람 입력 없이 한 번에 돈다. 묶음 하나(analysis 또는 click)를 2회.
#   JAR 하나 빌드(지금 HEAD — src는 운영 반영 main 4e28c556과 같아야 한다, 다르면 멈춤) → 이미지 → 가짜 서버 인증서·토큰
#   → run_burst.py 회차 2번 → 요약(report_burst.py: raw/replica/summary.md·summary.json) → 내림
# 조건은 3단계와 같다(0.125 CPU·기동과 예열만 1 CPU, CPU 2개 노출, 상한 764m, java에만 THP 끔, 가짜 외부 API·가짜 분석 110MiB 25초).
# JVM 설정은 운영에 반영한 c5(../../03-heavy-limits/reproduce/configs/c5-c1only.env)만 쓴다.
# compose는 3단계 파일 + compose.override.yml, 프로젝트 trova-memdiet-t59만 다룬다. 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다.
# 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만 연다 — 3단계(t56) 측정이 떠 있으면 멈춘다.
# 걸리는 시간(2026-12-03 실측): analysis 42분, click 103분. 상한 LIMIT_MIN(기본 analysis 100, click 170).
# 로그에는 레포 절대 경로 대신 <repo>를 남긴다(공개 레포). k6 로그의 Docker 내부 주소는 커밋 전에 따로 확인한다.
# 사용: bash docs/memory-diet/04-burst/reproduce/run_all.sh analysis
#       bash docs/memory-diet/04-burst/reproduce/run_all.sh click
set -uo pipefail

GROUP="${1:-}"
case "$GROUP" in
  analysis) DEFAULT_LIMIT=100 ;;
  click) DEFAULT_LIMIT=170 ;;
  *) echo "사용: run_all.sh analysis|click"; exit 2 ;;
esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
BASE="$REPO/docs/memory-diet/04-burst"
HEAVY="$REPO/docs/memory-diet/03-heavy-limits/reproduce"
RAW="$BASE/raw/replica/$GROUP"
PROJECT=trova-memdiet-t59
COMPOSE=(docker compose -f "$HEAVY/compose.yml" -f "$HERE/compose.override.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-$DEFAULT_LIMIT}"
PROD_REF="${PROD_REF:-4e28c556}"
REPS="${REPS:-1 2}"
START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))
export APP_MEMORY="${APP_MEMORY:-764m}"
export THP_MODE="${THP_MODE:-off}"
export FAKE_IMAGE_KIB="${FAKE_IMAGE_KIB:-600}"
export BURST_DIR="$HERE"
export APP_EXTRA_ENV="$HEAVY/configs/c5-c1only.env"
export APP_JAR=main

WORK="$(mktemp -d /private/tmp/trova-memdiet-t59.XXXXXX)"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused" JAR_DIR="$WORK/jars"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR" "$JAR_DIR"
chmod 700 "$WORK" "$CERT_DIR" "$PRIVATE_DIR"

# 이전 시도가 있으면 지우지 않고 옮겨 둔다(실패 이력도 남긴다). raw/replica-attempts/는 .gitignore에 있어 커밋되지 않는다.
if [ -d "$RAW" ]; then
  mkdir -p "$BASE/raw/replica-attempts"
  mv "$RAW" "$BASE/raw/replica-attempts/$GROUP-$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$RAW"
LOG="$RAW/run_all.log"
exec > >(tee -a "$LOG") 2>&1

say() { echo "$(date +%H:%M:%S) [run_all $GROUP] $*"; }

cleanup() {
  say "정리: 프로젝트 $PROJECT 내림, 임시 폴더 삭제"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans >/dev/null 2>&1
  rm -rf "$WORK"
  [ -n "${WATCHDOG:-}" ] && kill "$WATCHDOG" 2>/dev/null
}
trap cleanup EXIT
trap 'say "중단 신호"; pkill -TERM -f "reproduce/run_burst.py" 2>/dev/null; exit 130' INT TERM

MAIN_PID=$$
WATCH_END=$((START + LIMIT_MIN * 60))
(
  while [ "$(date +%s)" -lt "$WATCH_END" ]; do
    sleep 10
    kill -0 "$MAIN_PID" 2>/dev/null || exit 0
  done
  echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"
  pkill -TERM -f "reproduce/run_burst.py"
  kill -TERM "$MAIN_PID"
) &
WATCHDOG=$!

HEAD_SHA="$(git -C "$REPO" rev-parse --short HEAD)"
say "시작: HEAD $HEAD_SHA, 운영 기준 $PROD_REF, 상한 ${LIMIT_MIN}분, 앱 메모리 ${APP_MEMORY}, THP ${THP_MODE}, 회차 ${REPS}"

# 0. 사전 확인 — JAR에 들어갈 코드가 운영 반영 커밋과 같은지
if ! git -C "$REPO" diff --quiet "$PROD_REF" HEAD -- src build.gradle settings.gradle; then
  say "HEAD의 src·gradle이 $PROD_REF와 다르다 — 운영 반영 코드로 재려면 PROD_REF를 맞추거나 main에서 실행"; exit 2
fi
if [ -n "$(git -C "$REPO" status --porcelain -- src build.gradle settings.gradle)" ]; then
  say "src·gradle에 커밋 안 된 변경이 있다 — 멈춤"; exit 2
fi
docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
for port in 19196 19197; do
  if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then say "포트 $port 사용 중(다른 단계 측정?) — 멈춤"; exit 2; fi
done

# 1. JAR·이미지
say "JAR 빌드(HEAD $HEAD_SHA)"
(cd "$REPO" && ./gradlew --no-daemon --max-workers=2 -q bootJar 2>&1 | sed "s#$REPO#<repo>#g"; exit "${PIPESTATUS[0]}") \
  || { say "JAR 빌드 실패"; exit 3; }
cp "$REPO/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$JAR_DIR/main.jar"
echo "main $HEAD_SHA(src = $PROD_REF) sha256:$(shasum -a 256 "$JAR_DIR/main.jar" | cut -c1-16)" | tee "$JAR_DIR/main.txt" "$RAW/jars.txt"

say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }

# 2. 가짜 서버 인증서(복제 전용, 3일짜리, 끝나면 임시 폴더와 함께 삭제)·격리 토큰
cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-t59
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
chmod 644 "$CERT_DIR/fake.key" "$CERT_DIR/fake.pem"
docker run --rm -v "$CERT_DIR:/certs" trova-memdiet-t59-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
python3 "$REPO/docs/memory-diet/00-baseline/reproduce/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

# 3. 회차
FAILED=0
for rep in $REPS; do
  dir="$RAW/run-$GROUP-$rep"
  say "회차 $GROUP-$rep 시작"
  python3 "$HERE/run_burst.py" --group "$GROUP" --rep "$rep" --out "$dir" --deadline "$DEADLINE" || FAILED=1
  grep -q '"error"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
done

# 4. 요약(있는 묶음 모두)
say "요약 생성"
python3 "$HERE/report_burst.py" 2>&1 | sed "s#$REPO#<repo>#g"
[ "${PIPESTATUS[0]}" -eq 0 ] || FAILED=1

END=$(date +%s)
printf '{"group": "%s", "started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "head": "%s", "prod_ref": "%s", "app_memory": "%s", "thp_mode": "%s"}\n' \
  "$GROUP" "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$HEAD_SHA" "$PROD_REF" "$APP_MEMORY" "$THP_MODE" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED. 요약 <repo>/docs/memory-diet/04-burst/raw/replica/summary.md, 로그 <repo>/docs/memory-diet/04-burst/raw/replica/$GROUP/run_all.log"
exit $FAILED

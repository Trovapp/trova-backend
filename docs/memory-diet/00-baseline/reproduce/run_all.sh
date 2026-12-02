#!/usr/bin/env bash
# 서버 메모리 아끼기 0단계(#587) 복제 측정 전체를 사람 입력 없이 한 번에 돈다.
#   빌드(JAR·이미지) → 가짜 서버 인증서 → 회차 1·2(run_memdiet.py) → 표·차트(report_memdiet.py) → 관리자 대시보드 캡처 → 내림
# 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다. 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만 연다.
# 다른 compose 프로젝트(trova-grafana, trova-prometheus 등)는 건드리지 않는다 — 이 스크립트는 프로젝트 trova-memdiet-587만 다룬다.
# 시간 상한: LIMIT_MIN(기본 150분). 넘으면 감시 프로세스가 멈추고 내린다. 예상 소요 약 80~100분(회차 3개).
# 사용: bash docs/memory-diet/00-baseline/reproduce/run_all.sh
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
BASE="$REPO/docs/memory-diet/00-baseline"
RAW="$BASE/raw/replica"
PROJECT=trova-memdiet-587
COMPOSE=(docker compose -f "$HERE/compose.yml" -p "$PROJECT")
PY=/private/tmp/trova-534-report-venv/bin/python
LIMIT_MIN="${LIMIT_MIN:-150}"
START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))

WORK="$(mktemp -d /private/tmp/trova-memdiet-587.XXXXXX)"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR"
chmod 700 "$WORK" "$CERT_DIR" "$PRIVATE_DIR"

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

# 시간 상한 감시
( sleep $((LIMIT_MIN * 60)); echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"; pkill -TERM -f "reproduce/run_memdiet.py"; kill -TERM $$ ) &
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
# 측정은 표준 라이브러리만 쓰므로 python3. 차트는 matplotlib가 깔린 기존 폴더를 찾아 PYTHONPATH로만 붙인다(설치하지 않음).
# 첫 실행에서 venv의 pyvenv.cfg가 사라져 venv python이 matplotlib를 못 찾았다 — 그래서 site-packages를 직접 가리킨다.
PY_RUN=python3
CHART_PATH=""
for sp in /private/tmp/trova-534-report-venv/lib/python3.14/site-packages /private/tmp/t45-eval-venv/lib/python3.14/site-packages; do
  if [ -d "$sp/matplotlib" ] && [ -d "$sp/numpy" ]; then CHART_PATH="$sp"; break; fi
done
[ -z "$CHART_PATH" ] && say "matplotlib 폴더를 못 찾음 — 표(summary)만 만들고 차트는 생략"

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

# 3. 회차: 본 측정(사진 600KiB) 2회 + 큰 사진(3200KiB, 앱 상한 4MiB 안) 1회.
#    큰 사진은 첫 실행(2026-12-02 14:31~14:41, raw/replica-attempts/)에서 예열 중 힙 OOM·cgroup OOM이 난 조건을 다시 확인하는 회차다.
FAILED=0
run_rep() {  # 시나리오 이름, 회차, 사진 KiB
  local name="$1" rep="$2" kib="$3" dir="$RAW/run-$1-$2"
  say "회차 $name-$rep 시작(사진 ${kib}KiB)"
  FAKE_IMAGE_KIB="$kib" "$PY_RUN" "$HERE/run_memdiet.py" --scenario "$name" --rep "$rep" --out "$dir" --deadline "$DEADLINE" || FAILED=1
  grep -q '"error"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
}
run_rep main 1 600
run_rep main 2 600
run_rep bigphoto 1 3200

# 4. 표·차트
say "표·차트 생성"
if [ -n "$CHART_PATH" ]; then
  PYTHONPATH="$CHART_PATH" python3 "$HERE/report_memdiet.py" || FAILED=1
else
  NO_CHARTS=1 python3 "$HERE/report_memdiet.py" || FAILED=1
fi

# 5. 로컬 관리자 대시보드(서버·AI 화면) 캡처 — 꺼져 있으면 생략하고 기록
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
if curl -s -m 5 -o /dev/null http://127.0.0.1:4317/ && [ -x "$CHROME" ]; then
  "$CHROME" --headless=new --disable-gpu --no-first-run --user-data-dir="$WORK/chrome" --window-size=1440,2400 \
    --virtual-time-budget=20000 --screenshot="$BASE/img/local-admin-server.png" "http://127.0.0.1:4317/#/server" >/dev/null 2>&1 \
    && say "관리자 대시보드 캡처 저장" || say "관리자 대시보드 캡처 실패"
else
  say "관리자 대시보드(127.0.0.1:4317)가 꺼져 있어 캡처 생략" | tee "$RAW/admin-capture-skipped.txt"
fi

END=$(date +%s)
printf '{"started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "head": "%s"}\n' \
  "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$(git -C "$REPO" rev-parse --short HEAD)" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED. 로그 $LOG"
exit $FAILED

#!/usr/bin/env bash
# 요청 도착 모양 시험(#698) — 윈도우 Docker Desktop(WSL2) 복제에서 사람 입력 없이.
#   커밋 하나의 src만 git archive로 꺼내 JAR → 이미지 → 가짜 서버 인증서·토큰
#   → run_arrival.py 회차 2번(1회차 fwd: 초당 요청 수 찾기 + 경우들, 2회차 rev: 같은 경우를 거꾸로) → 요약(report_arrival.py) → 내림.
# 6단계 run_all.sh를 옮겼다. 복제 조건(0.125 CPU·기동과 예열만 1 CPU, CPU 2개 노출, 상한 764m, java에만 THP 끔,
# 가짜 외부 API, -Xmx144m + c5, 서버 설정 기본값: 동시 8·대기 100·대기 10초)은 같다. 바꾼 것:
#   - 비교 대상이 커밋 둘이 아니라 도착 모양이다. 커밋은 하나(measure 둘째 인수).
#   - 부하는 arrival.js(constant-arrival-rate). 회차마다 경우 순서를 바꾼다(ORDER, 기본 "fwd rev").
#   - 측정 시작 조건: 에뮬레이터 프로세스 0개, 호스트 남은 메모리 MIN_AVAIL_MB(기본 8000) 이상. 아니면 재지 않고 멈춘다.
# compose는 3단계 파일 + 이 폴더 compose.override.yml, 프로젝트 trova-arrival-698만 다룬다. 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다
# (앱이 붙는 네트워크는 internal이라 바깥 인터넷으로 나가지 못한다). 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만.
# 사용: bash docs/load-test/2026-12-29-arrival-pattern/reproduce/run_all.sh preflight              # 읽기만
#       bash docs/load-test/2026-12-29-arrival-pattern/reproduce/run_all.sh measure <커밋> [결과 폴더]  # 측정(상한 LIMIT_MIN 기본 120분)
#       bash docs/load-test/2026-12-29-arrival-pattern/reproduce/run_all.sh report [결과 폴더]           # 요약만 다시
#       bash docs/load-test/2026-12-29-arrival-pattern/reproduce/run_all.sh down                        # 이 프로젝트만 지움
set -uo pipefail

MODE="${1:-}"
case "$MODE" in
  preflight|measure|report|down) ;;
  *) echo "사용: run_all.sh preflight|measure <커밋> [결과 폴더]|report [결과 폴더]|down"; exit 2 ;;
esac

export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' PYTHONUTF8=1 PYTHONIOENCODING=utf-8 PYTHONDONTWRITEBYTECODE=1
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HERE="$(cygpath -m "$HERE")"
REPO="$(cygpath -m "$(cd "$HERE/../../../.." && pwd)")"
BASE="$REPO/docs/load-test/2026-12-29-arrival-pattern"
HEAVY="$REPO/docs/memory-diet/03-heavy-limits/reproduce"
BURST4="$REPO/docs/memory-diet/04-burst/reproduce"
case "$MODE" in
  measure) RAW_NAME="${3:-${RAW_NAME:-replica}}" ;;
  report) RAW_NAME="${2:-${RAW_NAME:-replica}}" ;;
  *) RAW_NAME="${RAW_NAME:-replica}" ;;
esac
case "$RAW_NAME" in
  *[!a-z0-9-]*|"") echo "결과 폴더 이름은 영소문자·숫자·-만: $RAW_NAME"; exit 2 ;;
esac
export RAW_NAME
RAW="$BASE/raw/$RAW_NAME"
PROJECT=trova-arrival-698
COMPOSE=(docker compose -f "$HEAVY/compose.yml" -f "$HERE/compose.override.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-120}"
ORDER="${ORDER:-fwd rev}"
MIN_AVAIL_MB="${MIN_AVAIL_MB:-8000}"
# 앞선 시도는 레포 밖으로 옮긴다(커밋하지 않음).
ATTEMPTS="${ATTEMPTS_DIR:-$(cygpath -m "${TEMP:-/tmp}")/trova-arrival-698-attempts}"
PY=python3
"$PY" -c "import sys" >/dev/null 2>&1 || PY=python
export APP_MEMORY="${APP_MEMORY:-764m}"
export THP_MODE="${THP_MODE:-off}"
export FAKE_IMAGE_KIB="${FAKE_IMAGE_KIB:-600}"
export BURST_DIR="$BURST4" SEED4_DIR="$BURST4" ARRIVAL_DIR="$HERE"
export APP_EXTRA_ENV="$HEAVY/configs/c5-c1only.env"
export APP_JAR=main

say() { echo "$(date +%H:%M:%S) [run_all $MODE] $*"; }

host_cpu() {
  typeperf "\\Processor(_Total)\\% Processor Time" -si 2 -sc 5 2>/dev/null | tr -d '\r' \
    | awk -F'","' 'NF == 2 { gsub(/"/, "", $2) } NF == 2 && $2 ~ /^[0-9.]+$/ { s += $2; n++ } END { if (n) printf "%.1f", s / n; else printf "null" }'
}
host_avail_mb() {
  typeperf '\Memory\Available MBytes' -sc 1 2>/dev/null | tr -d '\r' \
    | awk -F'","' 'NF == 2 { gsub(/"/, "", $2) } NF == 2 && $2 ~ /^[0-9.]+$/ && !found { printf "%.0f", $2; found = 1 } END { if (!found) printf "null" }'
}
emulator_count() {
  tasklist /FO CSV /NH 2>/dev/null | grep -ciE '^"(qemu-system-x86_64|emulator)\.exe"'
}
host_sample() {
  printf '{"t": %s, "label": "%s", "host_cpu_pct_avg10s": %s, "host_avail_mb": %s, "emulator_procs": %s}\n' \
    "$(date +%s)" "$1" "$(host_cpu)" "$(host_avail_mb)" "$(emulator_count)" >> "$RAW/host.jsonl"
  say "호스트 $1: $(tail -1 "$RAW/host.jsonl")"
}
top_procs() {
  tasklist /FO CSV /NH 2>/dev/null | tr -d '\r' \
    | awk -F'","' '{ n = $1; gsub(/"/, "", n); m = $5; gsub(/[^0-9]/, "", m); s[n] += m; c[n]++ } END { for (k in s) printf "%d\t%s\t%d\n", s[k] / 1024, k, c[k] }' \
    | sort -rn | head -12
}
# 측정 조건: 에뮬레이터 0개, 남은 메모리 MIN_AVAIL_MB 이상. 맞으면 0.
host_ready() {
  local emu avail
  emu="$(emulator_count)"
  avail="$(host_avail_mb)"
  say "호스트 조건: 에뮬레이터 ${emu}개, 남은 메모리 ${avail}MB (기준 0개·${MIN_AVAIL_MB}MB 이상)"
  [ "$emu" = 0 ] && [ "$avail" != null ] && [ "$avail" -ge "$MIN_AVAIL_MB" ]
}

if [ "$MODE" = down ]; then
  LABEL="label=com.docker.compose.project=$PROJECT"
  say "지울 컨테이너: $(docker ps -a --filter "$LABEL" --format '{{.Names}}' | tr '\n' ' ')"
  docker ps -aq --filter "$LABEL" | xargs -r docker rm -f >/dev/null
  docker volume ls -q --filter "$LABEL" | xargs -r docker volume rm >/dev/null
  docker network ls -q --filter "$LABEL" | xargs -r docker network rm >/dev/null
  say "남은 컨테이너(이 프로젝트): $(docker ps -a --filter "$LABEL" -q | wc -l)개"
  exit 0
fi

if [ "$MODE" = report ]; then
  "$PY" "$HERE/report_arrival.py" "$RAW" 2>&1 | sed "s#$REPO#<repo>#g"
  exit "${PIPESTATUS[0]}"
fi

if [ "$MODE" = preflight ]; then
  docker info >/dev/null 2>&1 && docker info --format 'NCPU {{.NCPU}}, MemTotal {{.MemTotal}}, cgroup v{{.CgroupVersion}}, OS {{.OperatingSystem}}' \
    || say "도커가 응답하지 않음(measure 전에 켠다)"
  say "떠 있는 컨테이너: $(docker ps --format '{{.Names}}' 2>/dev/null | tr '\n' ' ')"
  say "포트 19196·19197: $(netstat -ano | grep -cE '127\.0\.0\.1:1919[67] .*LISTENING')개 사용 중"
  say "호스트 CPU 평균(10초): $(host_cpu)%"
  host_ready && say "측정 조건 맞음" || say "측정 조건 안 맞음 — measure는 멈춘다"
  say "메모리 상위 프로세스(MB·이름·개수)"
  top_procs
  say "하네스 문법 확인(ast, .pyc를 남기지 않음)"
  "$PY" -c "import ast,sys; [ast.parse(open(p,encoding='utf-8').read()) for p in sys.argv[1:]]" "$HERE/run_arrival.py" "$HERE/report_arrival.py" \
    && echo "문법 이상 없음"
  exit 0
fi

REF="${2:-}"
[ -n "$REF" ] || { echo "사용: run_all.sh measure <커밋> [결과 폴더]"; exit 2; }
git -C "$REPO" rev-parse --verify -q "$REF^{commit}" >/dev/null || { echo "커밋을 찾지 못함: $REF"; exit 2; }
host_ready || { say "측정 조건이 맞지 않아 재지 않음(JAR·이미지 빌드도 하지 않음)"; exit 5; }

START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))
WORK="$(cygpath -m "$(mktemp -d)")"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused" JAR_DIR="$WORK/jars"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR" "$JAR_DIR" "$WORK/src"

if [ -d "$RAW" ]; then
  mkdir -p "$ATTEMPTS"
  mv "$RAW" "$ATTEMPTS/$RAW_NAME-$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$RAW"
LOG="$RAW/run_all.log"
exec > >(tee -a "$LOG") 2>&1

cleanup() {
  say "정리: 프로젝트 $PROJECT 내림, 임시 폴더 삭제"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans >/dev/null 2>&1
  rm -rf "$WORK"
  [ -n "${WATCHDOG:-}" ] && kill "$WATCHDOG" 2>/dev/null
}
trap cleanup EXIT
trap 'say "중단 신호"; [ -f "$WORK/py.pid" ] && kill "$(cat "$WORK/py.pid")" 2>/dev/null; exit 130' INT TERM

MAIN_PID=$$
WATCH_END=$((START + LIMIT_MIN * 60))
(
  while [ "$(date +%s)" -lt "$WATCH_END" ]; do
    sleep 10
    kill -0 "$MAIN_PID" 2>/dev/null || exit 0
  done
  echo "$(date +%H:%M:%S) [run_all] 시간 상한 ${LIMIT_MIN}분 초과 — 멈춤"
  [ -f "$WORK/py.pid" ] && kill "$(cat "$WORK/py.pid")" 2>/dev/null
  kill -TERM "$MAIN_PID"
) &
WATCHDOG=$!

HEAD_SHA="$(git -C "$REPO" rev-parse --short HEAD)"
say "시작: 하네스 HEAD $HEAD_SHA, 앱 커밋 $REF, 순서 '$ORDER', 상한 ${LIMIT_MIN}분"
host_sample "start"
top_procs

docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
if netstat -ano | grep -qE '127\.0\.0\.1:1919[67] .*LISTENING'; then say "포트 19196·19197 사용 중(다른 측정?) — 멈춤"; exit 2; fi

sha="$(git -C "$REPO" rev-parse --short "$REF")"
dir="$WORK/src/main"
mkdir -p "$dir"
git -C "$REPO" -c core.autocrlf=false archive --format=tar "$REF" | tar -x -C "$dir" || { say "소스 꺼내기 실패"; exit 3; }
say "JAR 빌드($sha)"
(cd "$dir" && bash ./gradlew --no-daemon --max-workers=2 -q bootJar 2>&1 | sed -e "s#$WORK#<work>#g" -e 's#[A-Za-z]:\\[^ ]*#<path>#g'; exit "${PIPESTATUS[0]}") \
  || { say "JAR 빌드 실패"; exit 3; }
cp "$dir/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$JAR_DIR/main.jar"
echo "main $sha sha256:$(sha256sum "$JAR_DIR/main.jar" | cut -c1-16)" | tee "$JAR_DIR/main.txt" | tee -a "$RAW/jars.txt"
rm -rf "$dir"

say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }

cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-698
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
docker run --rm -v "$CERT_DIR:/certs" trova-arrival-698-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
"$PY" "$REPO/docs/memory-diet/00-baseline/reproduce/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

FAILED=0
rep=0
STATE="$RAW/state.json"
for order in $ORDER; do
  rep=$((rep + 1))
  rdir="$RAW/run-$rep-$order"
  say "회차 $rep($order) 시작"
  host_sample "run-$rep-$order-start"
  "$PY" "$HERE/run_arrival.py" --rep "$rep" --order "$order" --out "$rdir" --state "$STATE" --deadline "$DEADLINE" &
  echo $! > "$WORK/py.pid"
  wait "$(cat "$WORK/py.pid")" || FAILED=1
  rm -f "$WORK/py.pid"
  host_sample "run-$rep-$order-end"
  grep -q '"error"' "$rdir/meta.json" 2>/dev/null && FAILED=1
  ls "$rdir"/gc.log* >/dev/null 2>&1 && gzip -f "$rdir"/gc.log*
done

say "요약 생성"
"$PY" "$HERE/report_arrival.py" "$RAW" 2>&1 | sed "s#$REPO#<repo>#g"
[ "${PIPESTATUS[0]}" -eq 0 ] || FAILED=1

END=$(date +%s)
printf '{"started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "harness_head": "%s", "app_ref": "%s", "order": "%s", "app_memory": "%s"}\n' \
  "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$HEAD_SHA" "$REF" "$ORDER" "$APP_MEMORY" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED"
exit $FAILED

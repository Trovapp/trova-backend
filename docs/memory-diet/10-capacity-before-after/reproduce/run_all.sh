#!/usr/bin/env bash
# 서버 메모리 아끼기 10단계(T88) — 메모리 개선 전·후가 같은 조건에서 동시 사용자 몇 명까지 버티나, Docker Desktop에서 사람 입력 없이.
# 실행 기기: 맥 Docker Desktop(2026-12-14 사용자 결정) 또는 윈도우 Docker Desktop(WSL2). 호스트 지표만 OS별로 읽고(아래 host_*), 측정 절차는 같다.
#   전·후 커밋의 src만 git archive로 꺼내 JAR 2개 → 이미지 → 가짜 서버 인증서·토큰
#   → run_capacity.py 회차 4번(ABBA: 전·후·후·전) → 요약(report_capacity.py) → 내림.
# 6단계 run_all.sh를 옮겼다. 조건(0.125 CPU·기동과 예열만 1 CPU, CPU 2개 노출, 상한 764m, java에만 THP 끔, Kafka 대기열, DB 연결 10,
# 가짜 외부 API·가짜 분석 파이썬 110MiB 25초, 자동 초안 끔)과 윈도우 대응(cygpath·MSYS_NO_PATHCONV·PYTHONUTF8·sha256sum·netstat)은 같다. 바꾼 것만:
#   - JVM 설정이 회차마다 다르다: 전 = 1단계 c1(G1, 메모리 개선 전 운영), 후 = 3단계 c5(SerialGC·C1만·아레나 2, 지금 운영).
#   - 경우 대신 단계: 사용자 흐름 10·20·30·50·75·100명(단계당 180초) + 영상 분석 10명당 1개(최대 5) — run_capacity.py.
#   - check 모드: 두 JAR를 짧게 띄워 같은 seed·하네스로 뜨는지 먼저 한 번 본다(판정 안 함).
# compose는 3단계 파일 + 이 폴더 compose.override.yml, 프로젝트 trova-memdiet-t88만 다룬다. 다른 compose 프로젝트·컨테이너·볼륨,
# 운영 서버·운영 DB·실제 외부 API는 건드리지 않는다. 포트는 127.0.0.1(19196 가짜 서버 제어, 19197 Prometheus)만.
# 사용: bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh preflight                                # 읽기만
#       bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh check <전 커밋> <후 커밋>                  # 뜨는지 확인(raw/check)
#       bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh measure <전 커밋> <후 커밋> [결과 폴더]    # 측정(상한 LIMIT_MIN 기본 300분)
#       bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh report [결과 폴더]                        # 요약만 다시
#       bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh down                                      # 이 프로젝트 컨테이너·볼륨·네트워크만 지움
set -uo pipefail

MODE="${1:-}"
case "$MODE" in
  preflight|check|measure|report|down) ;;
  *) echo "사용: run_all.sh preflight|check <전> <후>|measure <전 커밋> <후 커밋> [결과 폴더]|report [결과 폴더]|down"; exit 2 ;;
esac

export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' PYTHONUTF8=1 PYTHONIOENCODING=utf-8 PYTHONDONTWRITEBYTECODE=1
# 실행 기기: 맥(Darwin, macOS 기본 /bin/bash 3.2에서도 돈다) 또는 윈도우 Git Bash. 윈도우 동작은 그대로 두고 맥에서만 바꾼다.
IS_MAC=0
[ "$(uname -s)" = Darwin ] && IS_MAC=1
# 경로: 윈도우는 cygpath -m(C:/... 모양), cygpath가 없으면(맥) 그대로.
to_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s\n' "$1"; fi
}
sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi
}
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HERE="$(to_path "$HERE")"
REPO="$(to_path "$(cd "$HERE/../../../.." && pwd)")"
BASE="$REPO/docs/memory-diet/10-capacity-before-after"
HEAVY="$REPO/docs/memory-diet/03-heavy-limits/reproduce"
BURST4="$REPO/docs/memory-diet/04-burst/reproduce"
# 결과 폴더 이름(raw/<이름>). measure는 넷째 인수, report는 둘째 인수(없으면 RAW_NAME, 그것도 없으면 replica). check는 늘 check.
case "$MODE" in
  measure) RAW_NAME="${4:-${RAW_NAME:-replica}}" ;;
  report) RAW_NAME="${2:-${RAW_NAME:-replica}}" ;;
  check) RAW_NAME=check ;;
  *) RAW_NAME="${RAW_NAME:-replica}" ;;
esac
case "$RAW_NAME" in
  *[!a-z0-9-]*|"") echo "결과 폴더 이름은 영소문자·숫자·-만: $RAW_NAME"; exit 2 ;;
esac
export RAW_NAME
RAW="$BASE/raw/$RAW_NAME"
PROJECT=trova-memdiet-t88
COMPOSE=(docker compose -f "$HEAVY/compose.yml" -f "$HERE/compose.override.yml" -p "$PROJECT")
LIMIT_MIN="${LIMIT_MIN:-300}"
ORDER="${ORDER:-before after after before}"
[ "$MODE" = check ] && ORDER="before after"
PY=python3
"$PY" -c "import sys" >/dev/null 2>&1 || PY=python
export APP_MEMORY="${APP_MEMORY:-764m}"
export THP_MODE="${THP_MODE:-off}"
export FAKE_IMAGE_KIB="${FAKE_IMAGE_KIB:-600}"
export BURST_DIR="$BURST4" SEED4_DIR="$BURST4" FLOW10_DIR="$HERE"
# 회차별 JVM 설정. 전 = 메모리 개선 전 운영(G1), 후 = 지금 운영(c5).
BEFORE_ENV="$REPO/docs/memory-diet/01-jvm-flags/reproduce/configs/c1-base.env"
AFTER_ENV="$HEAVY/configs/c5-c1only.env"
# compose 보간용 기본값(빌드·down이 멈추지 않게). 회차마다 run_capacity.py가 덮는다.
export APP_JAR=before APP_EXTRA_ENV="$BEFORE_ENV"

say() { echo "$(date +%H:%M:%S) [run_all $MODE] $*"; }

# 호스트 CPU %(10초 평균). 윈도우: typeperf 2초 간격 5번. 맥: top -l 6 -s 2의 "CPU usage" user+sys를 첫 표본(누적값)을 빼고 5번 평균.
host_cpu() {
  if [ "$IS_MAC" = 1 ]; then
    top -l 6 -s 2 -n 0 2>/dev/null \
      | awk '/^CPU usage:/ { n++; if (n > 1) { u = $3; s = $5; gsub(/%/, "", u); gsub(/%/, "", s); t += u + s; k++ } } END { if (k) printf "%.1f", t / k; else printf "null" }'
    return
  fi
  typeperf "\\Processor(_Total)\\% Processor Time" -si 2 -sc 5 2>/dev/null | tr -d '\r' \
    | awk -F'","' 'NF == 2 { gsub(/"/, "", $2) } NF == 2 && $2 ~ /^[0-9.]+$/ { s += $2; n++ } END { if (n) printf "%.1f", s / n; else printf "null" }'
}
# 남은 메모리 MB. 윈도우: Available MBytes(머리줄은 둘째 칸이 숫자가 아니라 건너뛴다). 맥: vm_stat free+inactive+speculative 페이지 × 페이지 크기.
host_avail_mb() {
  if [ "$IS_MAC" = 1 ]; then
    vm_stat 2>/dev/null \
      | awk '/page size of/ { for (i = 1; i <= NF; i++) if ($i == "of") ps = $(i + 1) } /^Pages (free|inactive|speculative):/ { v = $NF; gsub(/\./, "", v); p += v; k++ } END { if (ps && k == 3) printf "%.0f", p * ps / 1048576; else printf "null" }'
    return
  fi
  typeperf '\Memory\Available MBytes' -sc 1 2>/dev/null | tr -d '\r' \
    | awk -F'","' 'NF == 2 { gsub(/"/, "", $2) } NF == 2 && $2 ~ /^[0-9.]+$/ && !found { printf "%.0f", $2; found = 1 } END { if (!found) printf "null" }'
}
emulator_count() {
  if [ "$IS_MAC" = 1 ]; then
    # pgrep은 자기 자신을 세지 않는다.
    pgrep -f 'qemu-system|emulator' 2>/dev/null | wc -l | tr -d ' '
    return
  fi
  tasklist /FO CSV /NH 2>/dev/null | grep -ciE '^"(qemu-system-x86_64|emulator)\.exe"'
}
# 19196·19197을 듣는 프로세스(이름·주소만, 사용자 이름 칸은 남기지 않는다). 없으면 빈 출력.
port_listeners() {
  if [ "$IS_MAC" = 1 ]; then
    lsof -nP -iTCP:19196 -iTCP:19197 -sTCP:LISTEN 2>/dev/null | awk 'NR > 1 { print $1, $(NF - 1), $NF }'
    return
  fi
  netstat -ano | grep -E '127\.0\.0\.1:1919[67] .*LISTENING'
}
other_containers() {
  docker ps --format '{{.Names}}' | grep -v "^$PROJECT-" | wc -l | tr -d ' '
}
gradle_daemons() {
  jps -l 2>/dev/null | grep -c 'GradleDaemon'
}
host_sample() {
  printf '{"t": %s, "label": "%s", "host_cpu_pct_avg10s": %s, "host_avail_mb": %s, "emulator_procs": %s, "other_containers": %s, "gradle_daemons": %s}\n' \
    "$(date +%s)" "$1" "$(host_cpu)" "$(host_avail_mb)" "$(emulator_count)" "$(other_containers)" "$(gradle_daemons)" >> "$RAW/host.jsonl"
  say "호스트 $1: $(tail -1 "$RAW/host.jsonl")"
}
top_procs() {
  # 메모리 상위 프로세스(이름·개수·작업 집합 합 MB). 사용자 경로·PC 이름은 남기지 않는다.
  if [ "$IS_MAC" = 1 ]; then
    # 맥: RSS(KB) 합, 이름은 실행 파일 basename만(경로·사용자 이름 버림).
    ps -A -o rss=,comm= 2>/dev/null \
      | awk '{ r = $1; $1 = ""; sub(/^ +/, ""); n = $0; sub(/.*\//, "", n); s[n] += r; c[n]++ } END { for (k in s) printf "%d\t%s\t%d\n", s[k] / 1024, k, c[k] }' \
      | sort -rn | head -12
    return
  fi
  tasklist /FO CSV /NH 2>/dev/null | tr -d '\r' \
    | awk -F'","' '{ n = $1; gsub(/"/, "", n); m = $5; gsub(/[^0-9]/, "", m); s[n] += m; c[n]++ } END { for (k in s) printf "%d\t%s\t%d\n", s[k] / 1024, k, c[k] }' \
    | sort -rn | head -12
}

if [ "$MODE" = down ]; then
  LABEL="label=com.docker.compose.project=$PROJECT"
  say "지울 컨테이너: $(docker ps -a --filter "$LABEL" --format '{{.Names}}' | tr '\n' ' ')"
  docker ps -aq --filter "$LABEL" | xargs -r docker rm -f >/dev/null
  docker volume ls -q --filter "$LABEL" | xargs -r docker volume rm >/dev/null
  docker network ls -q --filter "$LABEL" | xargs -r docker network rm >/dev/null
  say "남은 컨테이너(이 프로젝트): $(docker ps -a --filter "$LABEL" -q | wc -l)개"
  say "호스트 남은 메모리: $(host_avail_mb) MB"
  top_procs
  exit 0
fi

if [ "$MODE" = report ]; then
  "$PY" "$HERE/report_capacity.py" 2>&1 | sed "s#$REPO#<repo>#g"
  exit "${PIPESTATUS[0]}"
fi

if [ "$MODE" = preflight ]; then
  docker info >/dev/null 2>&1 || { say "도커가 응답하지 않음(켜지 않고 멈춤)"; exit 4; }
  say "도커 서버"
  docker version --format '{{.Server.Version}} {{.Server.Os}}/{{.Server.Arch}} kernel {{.Server.KernelVersion}}'
  docker info --format 'NCPU {{.NCPU}}, MemTotal {{.MemTotal}}, cgroup v{{.CgroupVersion}}, OS {{.OperatingSystem}}'
  say "떠 있는 컨테이너(이름·이미지·상태)"
  docker ps --format '{{.Names}}  {{.Image}}  {{.Status}}'
  say "이 프로젝트($PROJECT)의 남은 컨테이너"
  docker ps -a --filter "label=com.docker.compose.project=$PROJECT" --format '{{.Names}} {{.State}}' 2>&1 | head -20
  say "포트 19196·19197"
  PORTS="$(port_listeners)"
  [ -n "$PORTS" ] && echo "$PORTS" || echo "사용 없음"
  say "무거운 프로세스(에뮬레이터·안드로이드 스튜디오·다른 JVM·gradle) — 이름만"
  if [ "$IS_MAC" = 1 ]; then
    ps -A -o comm= | sed 's#.*/##' | grep -iE 'qemu|emulator|studio|java|gradle|node|com\.docker|Virtualization' | sort | uniq -c | head -30
  else
    tasklist /FO CSV /NH | grep -iE 'qemu|emulator|studio64|java|gradle|node|vmmem' | cut -d, -f1 | sort | uniq -c | head -30
  fi
  say "JVM(메인 클래스 이름만): $(jps -l 2>/dev/null | awk '{ print $2 }' | grep -v '^$' | sed 's#.*[\\/]##' | tr '\n' ' ')"
  say "호스트 CPU 평균(10초): $(host_cpu)%, 남은 메모리 $(host_avail_mb) MB, 에뮬레이터 프로세스 $(emulator_count)개, 다른 컨테이너 $(other_containers)개, Gradle 데몬 $(gradle_daemons)개"
  say "메모리 상위 프로세스(MB·이름·개수)"
  top_procs
  say "python $("$PY" --version 2>&1), java $(java -version 2>&1 | head -1)"
  say "하네스 문법 확인(ast, .pyc를 남기지 않음)"
  "$PY" -c "import ast,sys; [ast.parse(open(p,encoding='utf-8').read()) for p in sys.argv[1:]]" "$HERE/run_capacity.py" "$HERE/report_capacity.py" \
    && echo "문법 이상 없음"
  exit 0
fi

BEFORE_REF="${2:-}"
AFTER_REF="${3:-}"
if [ -z "$BEFORE_REF" ] || [ -z "$AFTER_REF" ]; then echo "사용: run_all.sh $MODE <전 커밋> <후 커밋>"; exit 2; fi
git -C "$REPO" rev-parse --verify -q "$BEFORE_REF^{commit}" >/dev/null || { echo "전 커밋을 찾지 못함: $BEFORE_REF"; exit 2; }
git -C "$REPO" rev-parse --verify -q "$AFTER_REF^{commit}" >/dev/null || { echo "후 커밋을 찾지 못함: $AFTER_REF"; exit 2; }

START=$(date +%s)
DEADLINE=$((START + LIMIT_MIN * 60 - 300))
WORK="$(to_path "$(mktemp -d)")"
export CERT_DIR="$WORK/certs" PRIVATE_DIR="$WORK/private" EVIDENCE_DIR="$WORK/evidence-unused" JAR_DIR="$WORK/jars"
mkdir -p "$CERT_DIR" "$PRIVATE_DIR" "$EVIDENCE_DIR" "$JAR_DIR" "$WORK/src"

# 이전 시도가 있으면 지우지 않고 옮겨 둔다. raw/replica-attempts/는 커밋하지 않는다(이 폴더 .gitignore).
if [ -d "$RAW" ]; then
  mkdir -p "$BASE/raw/replica-attempts"
  mv "$RAW" "$BASE/raw/replica-attempts/$RAW_NAME-$(date +%Y%m%d-%H%M%S)"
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
say "시작: 하네스 HEAD $HEAD_SHA, 전 $BEFORE_REF(c1), 후 $AFTER_REF(c5), 순서 '$ORDER', 상한 ${LIMIT_MIN}분, 앱 메모리 ${APP_MEMORY}, THP ${THP_MODE}"
host_sample "start"
say "메모리 상위 프로세스(MB·이름·개수)"
top_procs

# 0. 사전 확인 — 에뮬레이터·다른 컨테이너가 있으면 끄지 않고 멈춘다(사용자 작업일 수 있다).
docker info >/dev/null 2>&1 || { say "docker가 응답하지 않음"; exit 2; }
if [ "$(emulator_count)" != 0 ]; then say "에뮬레이터 프로세스 $(emulator_count)개 — 끄지 않고 멈춤"; exit 5; fi
if [ "$(other_containers)" != 0 ]; then say "다른 컨테이너가 떠 있음: $(docker ps --format '{{.Names}}' | tr '\n' ' ') — 멈춤"; exit 5; fi
if [ -n "$("${COMPOSE[@]}" ps -a -q 2>/dev/null)" ]; then
  say "같은 프로젝트($PROJECT) 컨테이너가 남아 있어 먼저 내림"
  "${COMPOSE[@]}" --profile load down -v --remove-orphans
fi
if [ -n "$(port_listeners)" ]; then say "포트 19196·19197 사용 중(다른 단계 측정?) — 멈춤"; exit 2; fi

# 1. JAR 2개(전·후 커밋의 소스만 꺼내 빌드 — 그 밖의 변경이 섞이지 않게). 빌드는 --no-daemon이라 Gradle 데몬을 남기지 않는다.
for side in before after; do
  ref="$BEFORE_REF"; [ "$side" = after ] && ref="$AFTER_REF"
  sha="$(git -C "$REPO" rev-parse --short "$ref")"
  dir="$WORK/src/$side"
  mkdir -p "$dir"
  git -C "$REPO" -c core.autocrlf=false archive --format=tar "$ref" | tar -x -C "$dir" || { say "$side 소스 꺼내기 실패"; exit 3; }
  say "JAR 빌드 $side($sha)"
  (cd "$dir" && bash ./gradlew --no-daemon --max-workers=2 -q bootJar 2>&1 | sed -e "s#$WORK#<work>#g" -e 's#[A-Za-z]:\\[^ ]*#<path>#g'; exit "${PIPESTATUS[0]}") \
    || { say "$side JAR 빌드 실패"; exit 3; }
  cp "$dir/build/libs/trova-backend-0.0.1-SNAPSHOT.jar" "$JAR_DIR/$side.jar"
  echo "$side $sha sha256:$(sha256_of "$JAR_DIR/$side.jar" | cut -c1-16)" | tee "$JAR_DIR/$side.txt" | tee -a "$RAW/jars.txt"
  rm -rf "$dir"
done
say "Gradle 데몬(빌드 뒤): $(gradle_daemons)개"

say "이미지 빌드"
"${COMPOSE[@]}" build app || { say "이미지 빌드 실패"; exit 3; }
say "도커 VM 커널 THP(시스템 값): $(docker run --rm trova-memdiet-t88-app cat /sys/kernel/mm/transparent_hugepage/enabled 2>&1)"

# 2. 가짜 서버 인증서(복제 전용, 3일짜리, 끝나면 임시 폴더와 함께 삭제)·격리 토큰
cat > "$WORK/san.cnf" <<'EOF'
[req]
distinguished_name=dn
x509_extensions=v3
prompt=no
[dn]
CN=fake-external-t88
[v3]
subjectAltName=DNS:generativelanguage.googleapis.com,DNS:places.googleapis.com,DNS:dapi.kakao.com,DNS:img.fakecdn.test,DNS:blog.fakeblog.test
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl req -x509 -newkey rsa:2048 -nodes -days 3 -keyout "$CERT_DIR/fake.key" -out "$CERT_DIR/fake.pem" -config "$WORK/san.cnf" 2>/dev/null \
  || { say "인증서 생성 실패"; exit 3; }
docker run --rm -v "$CERT_DIR:/certs" trova-memdiet-t88-app keytool -importcert -noprompt -alias fake-external -file /certs/fake.pem \
  -keystore /certs/truststore.p12 -storetype PKCS12 -storepass changeit >/dev/null || { say "truststore 생성 실패"; exit 3; }
"$PY" "$REPO/docs/memory-diet/00-baseline/reproduce/make_tokens.py" "$PRIVATE_DIR/tokens.json" || exit 3

# 3. 회차(measure: ABBA, check: 전·후 한 번씩 짧게)
CHECK_FLAG=""
[ "$MODE" = check ] && CHECK_FLAG="--check"
FAILED=0
rep=0
for side in $ORDER; do
  rep=$((rep + 1))
  dir="$RAW/run-$rep-$side"
  envf="$BEFORE_ENV"; [ "$side" = after ] && envf="$AFTER_ENV"
  host_sample "run-$rep-$side-start"
  if [ "$(emulator_count)" != 0 ] || [ "$(other_containers)" != 0 ]; then
    say "회차 $rep 앞: 에뮬레이터 $(emulator_count)개·다른 컨테이너 $(other_containers)개 — 끄지 않고 멈춤"; FAILED=1; break
  fi
  say "회차 $rep($side) 시작"
  "$PY" "$HERE/run_capacity.py" --jar "$side" --extra-env "$envf" --rep "$rep" --out "$dir" --deadline "$DEADLINE" $CHECK_FLAG &
  echo $! > "$WORK/py.pid"
  wait "$(cat "$WORK/py.pid")" || FAILED=1
  rm -f "$WORK/py.pid"
  host_sample "run-$rep-$side-end"
  # 값이 빈 "error": ""(작업 목록의 빈 칸)는 실패가 아니다 — 값이 있을 때만 실패
  grep -Eq '"error": *"[^"]' "$dir/meta.json" 2>/dev/null && FAILED=1
  grep -q '"deadline_hit"' "$dir/meta.json" 2>/dev/null && FAILED=1
  ls "$dir"/gc.log* >/dev/null 2>&1 && gzip -f "$dir"/gc.log*
done

# 4. 요약
if [ "$MODE" = measure ]; then
  say "요약 생성"
  "$PY" "$HERE/report_capacity.py" 2>&1 | sed "s#$REPO#<repo>#g"
  [ "${PIPESTATUS[0]}" -eq 0 ] || FAILED=1
fi

END=$(date +%s)
printf '{"mode": "%s", "started": %s, "finished": %s, "minutes": %s, "limit_min": %s, "failed": %s, "harness_head": "%s", "before": "%s", "after": "%s", "before_env": "c1-base", "after_env": "c5-c1only", "order": "%s", "app_memory": "%s", "thp_mode": "%s"}\n' \
  "$MODE" "$START" "$END" "$(( (END - START) / 60 ))" "$LIMIT_MIN" "$FAILED" "$HEAD_SHA" "$BEFORE_REF" "$AFTER_REF" "$ORDER" "$APP_MEMORY" "$THP_MODE" > "$RAW/run_all-meta.json"
say "끝: $(( (END - START) / 60 ))분, 실패 표시 $FAILED. 결과 <repo>/docs/memory-diet/10-capacity-before-after/raw/$RAW_NAME/"
exit $FAILED

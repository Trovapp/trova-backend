#!/usr/bin/env bash
# 요청 도착 모양 시험(#698) 두 대 구성의 맥 쪽 실행 스크립트 하나. 맥 기본 bash 3.2와 k6 2.2.0에서 돈다(연관 배열·mapfile 안 씀).
# 서버(Windows)는 server.py up으로 미리 떠 있어야 한다. 서버를 띄우고 내리는 일은 하지 않는다.
#
#   bash run_mac.sh --base http://<Windows IP>:18080 [--out <폴더>] [--rate R] [--passes 2]
#   bash run_mac.sh --base http://<Windows IP>:18080 --only-w100 --rate 160   # 100ms 회차만 다시
#   bash run_mac.sh --base http://<Windows IP>:18080 --only-retry-server --rate 160 --tag before --passes 3   # #703 전후 비교
#
# --only-retry-server(#703): 서버가 준 Retry-After를 앱처럼 지켜 다시 보내는 경우만 잰다(RETRY=server). R 찾기는 건너뛰고
#   S1 확인(고른 도착 초당 round(0.5 × R) 30초, 바쁘지 않을 때 응답이 바뀌지 않는지) 한 번 뒤 N2를 100ms에 보내는 경우를 --passes번.
#   이름표 앞에 --tag(before·after 등)를 붙인다. 5초마다 CPU를 한 코어의 20% 넘게 쓴 프로그램을 mac-procs.log에 남긴다
#   (측정·운영체제 관련 이름 말고는 '기타'로 가림).
#
# --only-w100: 본 측정(2026-12-29 15:32 끝)에서 100ms 몰림의 뒤쪽 번호가 잘려(k6 늦은 출발, 단계 105ms) 100ms 경우만 다시 잰다.
#   R은 --rate로 고정(본 측정 R=160)하고 R 찾기·1000ms·500ms·S4·스트레스는 건너뛴다. 경우는 n1, n2, 다시 시도 두 방식,
#   스파이크 n1·n2(모두 100ms)이고 2회차는 순서를 거꾸로 한다. 이름표는 앞 결과와 겹치지 않게 r2- 를 앞에 붙인다.
#
# 차례
#   1. 기본 지연: /actuator/health 100회(0.2초 간격) → latency.txt. 맥 CPU: top 2초마다 → mac-cpu.log(80% 넘은 표본 수를 끝에 적음).
#   2. 버티는 초당 요청 수 R 찾기: 고른 도착(constant-arrival-rate) 30초씩, --start-rate(기본 10)에서 두 배씩 올려 처음 실패한 곳을 찾고
#      통과·실패 사이를 두 번 반으로 나눈다. 판정은 analyze.py(503·응답 없음·5xx 0, 발생기 정상, p95 1초 이하, 줄이 자라지 않음).
#      --rate를 주면 건너뛴다.
#   3. 몰림 크기: N1 = R + 8 + 80(1초에 고르게 보내면 계산상 줄이 80까지만 참), N2 = 2 × N1(1초에 고르게 보내도 넘침).
#   4. 회차(--passes, 기본 2). 1회차는 창 1000→500→100ms, 2회차는 100→500→1000ms(순서를 바꿔 되풀이).
#      회차마다: N1 세 모양, N2 세 모양, 다시 시도 두 방식(N2를 100ms에: 5초 뒤 한꺼번에 / 5초 + 0~5초 흩어서, 2회차는 순서 바꿈),
#      S4(N1을 100ms에 VU 10개로, 부하 발생기가 정한 시각에 못 보내는 상황을 일부러 만듦). 경우 사이 --cooldown(기본 20초).
#      모양 경우는 몰림 10초 전부터 60초 동안 탐침(1초마다 /api/trips)이 돈다. 한 경우 약 1분 30초.
#      스파이크: 평소 부하(초당 round(0.3 × R), 몰림 10초 전부터 60초)를 깐 채 N1·N2를 500ms·100ms에 몬다(평소 부하 없는 같은 몰림은 위 모양 경우).
#   5. 부하 발생기가 정한 시각에 못 보낸 경우(S4 말고)는 한 번 다시 잰다. 앞 시도는 cases.jsonl에 남고 요약에서 "제외"로 보인다.
#   6. 스트레스(맨 끝, 서버를 가장 무겁게 하므로): 고른 도착을 1.2R → 1.5R → 2R → 0.5R로 각 --hold초(기본 60) 멈추지 않고 이어 보낸다.
#      마지막 0.5R 단계에서 평소로 돌아오는 시간을 잰다(기준 = R 회차 p95). 앱 health가 3번 잇달아 실패하면 k6가 멈추고, 그 단계를 한계로 적는다.
# 결과: --out(기본 ./out/<시각>-arrival)에 cases.jsonl(경우마다 한 줄), requests-<경우>.csv.gz(요청마다 보낸 시각·상태·걸린 시간),
#       k6-<경우>.log, latency.txt, mac-cpu.log, summary.txt. Windows로 옮겨 server.py report --mac <폴더>로 서버 기록과 합친다.
# 필요한 것: k6 2.2.0, python3(3.8 이상), 레포 안에서 실행(경로를 이 파일 기준으로 찾는다).
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOKMAKER="$HERE/../../2026-12-split-machine/reproduce/make_tokens.py"
BASE="" OUT="" PRIVATE="$HOME/.trova-t89" USERS=750 RATE="" START_RATE=10 MAX_RATE=2560 PASSES=2 COOLDOWN=20
RATE_S=30 PRE_S=10 PROBE_S=60 HOLD=60 ONLY_W100=0 PREFIX="" ONLY_RS=0 TAG=""

while [ $# -gt 0 ]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --private) PRIVATE="$2"; shift 2 ;;
    --users) USERS="$2"; shift 2 ;;
    --rate) RATE="$2"; shift 2 ;;
    --start-rate) START_RATE="$2"; shift 2 ;;
    --max-rate) MAX_RATE="$2"; shift 2 ;;
    --passes) PASSES="$2"; shift 2 ;;
    --cooldown) COOLDOWN="$2"; shift 2 ;;
    --hold) HOLD="$2"; shift 2 ;;
    --only-w100) ONLY_W100=1; PREFIX="r2-"; shift ;;
    --only-retry-server) ONLY_RS=1; shift ;;
    --tag) TAG="$2"; shift 2 ;;
    *) echo "모르는 인수: $1"; exit 2 ;;
  esac
done
[ -n "$BASE" ] || { echo "--base가 필요합니다"; exit 2; }
if [ "$ONLY_W100" = 1 ] && [ -z "$RATE" ]; then echo "--only-w100에는 --rate가 필요합니다(본 측정 R=160)"; exit 2; fi
if [ "$ONLY_RS" = 1 ]; then
  [ -n "$RATE" ] && [ -n "$TAG" ] || { echo "--only-retry-server에는 --rate와 --tag가 필요합니다"; exit 2; }
  PREFIX="${TAG}-"
fi
command -v k6 >/dev/null || { echo "k6가 없습니다"; exit 2; }
command -v python3 >/dev/null || { echo "python3가 없습니다"; exit 2; }
SUFFIX=arrival; [ "$ONLY_W100" = 1 ] && SUFFIX=arrival-w100; [ "$ONLY_RS" = 1 ] && SUFFIX="retry-server-$TAG"
OUT="${OUT:-$HERE/out/$(date +%Y%m%d-%H%M%S)-$SUFFIX}"
mkdir -p "$OUT" "$PRIVATE"
chmod 700 "$PRIVATE"
TOKENS="$PRIVATE/tokens.json"
SUMMARY="$OUT/summary.txt"
say() { echo "$(date +%H:%M:%S) [run_mac] $*" | tee -a "$SUMMARY"; }

python3 "$TOKMAKER" --users "$USERS" --out "$TOKENS" || exit 2
curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 || { echo "서버 health 실패: $BASE"; exit 2; }

say "시작: 서버 ${BASE}, 결과 ${OUT}, 회차 ${PASSES}"
{ sysctl -n machdep.cpu.brand_string; sysctl -n hw.ncpu; sysctl -n hw.memsize; sw_vers -productVersion; k6 version; python3 --version; bash --version | head -1; } > "$OUT/mac-info.txt" 2>&1
say "기본 지연: /actuator/health 100회"
for _ in $(seq 1 100); do
  curl -s -m 5 -o /dev/null -w '%{time_connect} %{time_total}\n' "$BASE/actuator/health" || echo "fail fail"
  sleep 0.2
done > "$OUT/latency-raw.txt"
python3 - "$OUT/latency-raw.txt" > "$OUT/latency.txt" <<'PY'
import sys
rows = [l.split() for l in open(sys.argv[1]) if l.strip()]
ok = [(float(a) * 1000, float(b) * 1000) for a, b in rows if a != "fail"]
print("health %d회 중 성공 %d회 (ms)" % (len(rows), len(ok)))
for i, name in ((0, "time_connect"), (1, "time_total")):
    v = sorted(x[i] for x in ok)
    if v:
        pick = lambda q: v[min(len(v) - 1, int(q * len(v)))]
        print("%s p50 %.1f p95 %.1f 최대 %.1f" % (name, pick(0.5), pick(0.95), v[-1]))
PY
tee -a "$SUMMARY" < "$OUT/latency.txt"

( top -l 0 -s 2 -n 0 | while IFS= read -r line; do
    case "$line" in "CPU usage:"*) echo "$(date +%s) $line" ;; esac
  done ) > "$OUT/mac-cpu.log" &
CPU_PID=$!
PROCS_PID=""
if [ "$ONLY_RS" = 1 ]; then
  # 프로그램 기록(#698 7.1 교훈). 한 코어의 20% 넘게 쓴 것만, 측정·운영체제 관련이 아닌 이름은 '기타'로 가린다.
  ( while :; do
      ps -Ao pcpu=,comm= | awk -v t="$(date +%s)" '$1 > 20 {
        n = $2; sub(".*/", "", n)
        if (n !~ /^(k6|python3?|bash|top|curl|WindowServer|kernel_task|mds|mds_stores|mdworker.*|mediaanalysisd|mobileassetd|com\.docker.*|Docker.*|com\.apple\.Virtualization.*|java|node|gradle.*|softwareupdated|backupd)$/) n = "기타"
        printf "%s %s %s\n", t, $1, n }'
      sleep 5
    done ) > "$OUT/mac-procs.log" 2>/dev/null &
  PROCS_PID=$!
fi
cleanup() {
  pkill -P "$CPU_PID" 2>/dev/null
  kill "$CPU_PID" 2>/dev/null
  [ -n "$PROCS_PID" ] && { pkill -P "$PROCS_PID" 2>/dev/null; kill "$PROCS_PID" 2>/dev/null; }
  local hot total
  total=$(wc -l < "$OUT/mac-cpu.log" | tr -d ' ')
  hot=$(awk '{gsub("%","",$0); for(i=1;i<=NF;i++) if($i=="idle") { if ($(i-1)+0 < 20) n++ } } END {print n+0}' "$OUT/mac-cpu.log")
  say "맥 CPU 80% 넘은 표본: ${hot} / ${total} (넘은 구간 결과는 믿지 않는다)"
}
trap cleanup EXIT

# k6 한 번 + 분석 한 줄. 인수: 이름표, analyze.py 인수(따옴표 하나로), k6 -e 인수들...
run_k6() {
  local label="$1" an="$2"
  shift 2
  k6 run --quiet --out "json=$OUT/points-$label.json" -e "BASE=$BASE" -e "TOKENS=$TOKENS" -e "USERS=$USERS" -e "LABEL=$label" "$@" \
    "$HERE/arrival_mac.js" > "$OUT/k6-$label.log" 2>&1
  # shellcheck disable=SC2086
  python3 "$HERE/analyze.py" case --points "$OUT/points-$label.json" --label "$label" --out-dir "$OUT" $an | tee -a "$SUMMARY"
  return "${PIPESTATUS[0]}"
}

rate_trial() {  # 초당 수 → 통과면 0
  local r="$1"
  say "고른 도착 초당 ${r}건 ${RATE_S}초"
  run_k6 "rate-$r" "--mode rate --n $((r * RATE_S)) --duration-s $RATE_S --rate $r" -e MODE=rate -e "RATE=$r" -e "DURATION_S=$RATE_S"
  local rc=$?
  sleep "$COOLDOWN"
  return $rc
}

if [ -z "$RATE" ]; then
  good="" bad="" r="$START_RATE"
  while [ "$r" -le "$MAX_RATE" ]; do
    if rate_trial "$r"; then good="$r"; r=$((r * 2)); else bad="$r"; break; fi
  done
  [ -n "$good" ] || { say "초당 ${START_RATE}건도 버티지 못함. --start-rate를 낮춰 다시"; exit 3; }
  if [ -n "$bad" ]; then
    for _ in 1 2; do
      mid=$(( (good + bad) / 2 ))
      if [ "$mid" -le "$good" ] || [ "$mid" -ge "$bad" ]; then break; fi
      if rate_trial "$mid"; then good="$mid"; else bad="$mid"; fi
    done
  fi
  RATE="$good"
elif [ "$ONLY_W100" = 1 ]; then
  say "100ms 회차만 다시: R=${RATE} 고정(본 측정 값), R 찾기·확인 회차 건너뜀"
elif [ "$ONLY_RS" = 1 ]; then
  say "서버 Retry-After 다시 시도만(#703, ${TAG}): R=${RATE} 고정, R 찾기 건너뜀"
else
  say "주어진 R=${RATE}을 고른 도착 한 번으로 확인(스트레스 회복 기준 p95를 얻으려고)"
  rate_trial "$RATE" || say "주어진 R=${RATE}에서 통과하지 못함(그대로 진행, README에 적는다)"
fi
BASELINE_P95=$(python3 -c "
import json,sys
rows=[json.loads(l) for l in open(sys.argv[1]) if l.strip()]
ok=[r for r in rows if r.get('mode')=='rate' and r.get('rate')==int(sys.argv[2])]
print(ok[-1]['p95_ms'] if ok else 0)" "$OUT/cases.jsonl" "$RATE" 2>/dev/null || echo 0)
BASE_RATE=$(( (RATE * 3 + 5) / 10 ))
set -- $(python3 "$HERE/analyze.py" plan --rate "$RATE")
N1="$1" N2="$2"
say "버티는 초당 요청 수 R=${RATE}(그 회차 p95 ${BASELINE_P95}ms), N1=${N1}, N2=${N2}, 스파이크 평소 부하 초당 ${BASE_RATE}"

# 모양 경우 하나. 인수: 회차, 이름, 상황, 총수, 창 ms, 다시 시도, VU(0 = 넉넉히), 평소 부하 초당(0 = 없음)
shape() {
  local pass="$1" name="$2" scen="$3" n="$4" w="$5" retry="$6" vus="$7" base="${8:-0}" label try rc
  label="${PREFIX}p${pass}-${name}"
  for try in 1 2; do
    say "회차 ${pass} ${name}(${scen}): ${n}건을 ${w}ms에, 다시 시도 ${retry}"
    run_k6 "$label" "--mode shape --n $n --window-ms $w --name $name --scenario $scen --retry $retry --plan-rate $RATE --base-rate $base" \
      -e MODE=shape -e "N=$n" -e "WINDOW_MS=$w" -e "PRE_S=$PRE_S" -e "PROBE_S=$PROBE_S" -e "RETRY=$retry" -e "VUS=$vus" -e "BASE_RATE=$base"
    rc=$?
    sleep "$COOLDOWN"
    # S4는 일부러 못 보내게 만든 경우라 다시 재지 않는다. 그 밖은 발생기가 밀렸으면 한 번 다시 잰다.
    if [ "$scen" = S4 ] || [ "$try" = 2 ]; then break; fi
    if tail -1 "$SUMMARY" | grep -q "발생기 정상"; then break; fi
    say "부하 발생기가 정한 시각에 못 보냄: ${label} 다시 잼"
    label="${label}-again"
  done
  return $rc
}

if [ "$ONLY_RS" = 1 ]; then
  HALF=$(( (RATE + 1) / 2 ))
  say "S1: 고른 도착 초당 ${HALF}건 ${RATE_S}초(바쁘지 않을 때)"
  run_k6 "${PREFIX}s1-rate-$HALF" "--mode rate --n $((HALF * RATE_S)) --duration-s $RATE_S --rate $HALF" \
    -e MODE=rate -e "RATE=$HALF" -e "DURATION_S=$RATE_S"
  sleep "$COOLDOWN"
  pass=1
  while [ "$pass" -le "$PASSES" ]; do
    shape "$pass" n2-w100-retry-server S3 "$N2" 100 server 0
    pass=$((pass + 1))
  done
  curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 && say "끝난 뒤 앱 health 정상" || say "끝난 뒤 앱 health 실패"
  say "끝. 결과 폴더 ${OUT}를 Windows로 옮긴다"
  exit 0
fi

if [ "$ONLY_W100" = 1 ]; then
  pass=1
  while [ "$pass" -le "$PASSES" ]; do
    cases="n1 n2 sync jitter spike1 spike2"
    [ $((pass % 2)) -eq 0 ] && cases="spike2 spike1 jitter sync n2 n1"
    for c in $cases; do
      case "$c" in
        n1) shape "$pass" n1-w100 S2 "$N1" 100 none 0 ;;
        n2) shape "$pass" n2-w100 S2 "$N2" 100 none 0 ;;
        sync|jitter) shape "$pass" "n2-w100-retry-$c" S3 "$N2" 100 "$c" 0 ;;
        spike1) shape "$pass" spike-n1-w100 spike "$N1" 100 none 0 "$BASE_RATE" ;;
        spike2) shape "$pass" spike-n2-w100 spike "$N2" 100 none 0 "$BASE_RATE" ;;
      esac
    done
    pass=$((pass + 1))
  done
  curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 && say "끝난 뒤 앱 health 정상" || say "끝난 뒤 앱 health 실패"
  say "끝. 결과 폴더 ${OUT}를 Windows로 옮겨 server.py report --mac <본 측정 폴더> <이 폴더>"
  exit 0
fi

pass=1
while [ "$pass" -le "$PASSES" ]; do
  if [ $((pass % 2)) -eq 1 ]; then windows="1000 500 100"; retries="sync jitter"; else windows="100 500 1000"; retries="jitter sync"; fi
  for w in $windows; do
    scen=shape; [ "$w" = 1000 ] && scen=S1; [ "$w" = 100 ] && scen=S2
    shape "$pass" "n1-w$w" "$scen" "$N1" "$w" none 0
  done
  for w in $windows; do
    scen=shape; [ "$w" = 100 ] && scen=S2
    shape "$pass" "n2-w$w" "$scen" "$N2" "$w" none 0
  done
  for rt in $retries; do
    shape "$pass" "n2-w100-retry-$rt" S3 "$N2" 100 "$rt" 0
  done
  shape "$pass" "n1-w100-vus10" S4 "$N1" 100 none 10
  for w in $windows; do
    [ "$w" = 1000 ] && continue
    shape "$pass" "spike-n1-w$w" spike "$N1" "$w" none 0 "$BASE_RATE"
    shape "$pass" "spike-n2-w$w" spike "$N2" "$w" none 0 "$BASE_RATE"
  done
  pass=$((pass + 1))
done

R12=$(( (RATE * 12 + 5) / 10 )) R15=$(( (RATE * 15 + 5) / 10 )) R20=$((RATE * 2)) R05=$(( (RATE + 1) / 2 ))
say "스트레스: 초당 ${R12} → ${R15} → ${R20} → ${R05}, 단계마다 ${HOLD}초(멈추지 않고 이어서)"
run_k6 stress "--mode stress --n 0 --stress-rates $R12,$R15,$R20,$R05 --hold-s $HOLD --baseline-p95 $BASELINE_P95" \
  -e MODE=stress -e "STRESS_RATES=$R12,$R15,$R20,$R05" -e "HOLD_S=$HOLD"
if grep -q "health 3번" "$OUT/k6-stress.log"; then say "스트레스 중 앱 health 3번 잇달아 실패: k6가 멈춤. 마지막으로 보낸 단계를 한계로 적는다"; fi
curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 && say "스트레스 뒤 앱 health 정상" || say "스트레스 뒤 앱 health 실패: 앱이 꺼졌거나 응답하지 않음"
say "끝. 결과 폴더 ${OUT}를 Windows로 옮겨 server.py report --mac <폴더>"

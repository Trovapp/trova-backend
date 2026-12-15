#!/usr/bin/env bash
# T89 맥 쪽 k6 실행 도구. 서버(Windows 노트북)는 같은 공유기 안 주소로 받는다. 서버를 띄우고 내리는 일은 Windows harness.py가 한다.
#
#   bash run_mac.sh --base http://<Windows IP>:18080 --scenario s1|s2|s3|s4 [옵션]
#
# 하는 일
#   1. 기본 지연: curl로 /actuator/health 100회(0.2초 간격, time_connect·time_total) → latency.txt(p50·p95·최대).
#      ping 100회도 ping.txt에 남기지만 참고용이며 실패해도 계속한다(Windows 방화벽이 ICMP를 막는다).
#   2. 맥 CPU: top을 2초마다 → mac-cpu.log(시각, user, sys, idle). 끝나면 이 스크립트가 띄운 top만 끈다.
#      idle이 20% 아래(맥 CPU 80% 넘음)인 표본 수를 summary.txt에 적는다. 그 구간 결과는 믿지 않는다(PRD 3절).
#   3. 토큰: make_tokens.py로 레포 밖 폴더(--private, 기본 ~/.trova-t89)에 만든다(seed 규칙과 같아 DB를 읽지 않음).
#   4. 시나리오
#      s1  T91 flow.js 그대로(대안 찾기 15%, SSE 60%). 단계 --stages(기본 10,30,50,75,100,150,200), 단계당 --duration(기본 180s), 사이 30초.
#          흐름 안 영상 공유는 끈다(SHARE_RATIO=0, 분석은 S3·S4에서 따로). 대안 찾기 비율은 --alt-ratio(Google 상한에 닿으면 0).
#      s2  몰림. --stages(기본 20,50,100)명이 같은 순간 같은 여행 상세·같은 장소 사진. 사이 30초.
#      s3  동시 분석. --stages(기본 1,2,3,5,8)개를 같은 순간 시작, 끝날 때까지. 회차마다 영상을 바꾼다(--url-start부터 차례로).
#          실패 이유 AI_QUOTA(Gemini 한도)가 한 건이라도 나오면 다음 회차를 멈춘다. 서버 관문도 Gemini 429 한 건에 Gemini를 멈춘다.
#      s4  혼합. S1 50명(--duration) + 30초 뒤 S3 3개.
#   5. 결과: --out 폴더(기본 ./out/<시각>-<시나리오>)에 k6 JSON·로그·summary.txt
#
# 필요한 것: k6(brew install k6), python3. 레포 안에서 실행한다(경로를 이 파일 기준으로 찾는다).
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LT="$(cd "$HERE/../../.." && pwd)"   # docs/load-test
FLOW="$LT/2026-12-15-prod-capacity/reproduce/flow.js"
BASE="" SCENARIO="" STAGES="" DURATION="180s" OUT="" PRIVATE="$HOME/.trova-t89" USERS=750 CROWD_TRIP="" ALT_RATIO=0.15
URLS="$LT/../memory-diet/07-memory-aware-limits/reproduce/urls.txt" URL_START=0 OFFSET=280 COOLDOWN=30

while [ $# -gt 0 ]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --scenario) SCENARIO="$2"; shift 2 ;;
    --stages) STAGES="$2"; shift 2 ;;
    --duration) DURATION="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --private) PRIVATE="$2"; shift 2 ;;
    --users) USERS="$2"; shift 2 ;;
    --crowd-trip) CROWD_TRIP="$2"; shift 2 ;;
    --alt-ratio) ALT_RATIO="$2"; shift 2 ;;
    --urls) URLS="$2"; shift 2 ;;
    --url-start) URL_START="$2"; shift 2 ;;
    --offset) OFFSET="$2"; shift 2 ;;
    --cooldown) COOLDOWN="$2"; shift 2 ;;
    *) echo "모르는 인수: $1"; exit 2 ;;
  esac
done
[ -n "$BASE" ] && [ -n "$SCENARIO" ] || { echo "--base와 --scenario가 필요합니다"; exit 2; }
command -v k6 >/dev/null || { echo "k6가 없습니다(brew install k6)"; exit 2; }
CROWD_TRIP="${CROWD_TRIP:-$((USERS + 1))}"
OUT="${OUT:-$HERE/out/$(date +%Y%m%d-%H%M%S)-$SCENARIO}"
mkdir -p "$OUT" "$PRIVATE"
chmod 700 "$PRIVATE"
TOKENS="$PRIVATE/tokens.json"
SUMMARY="$OUT/summary.txt"
say() { echo "$(date +%H:%M:%S) [run_mac] $*" | tee -a "$SUMMARY"; }

python3 "$HERE/../make_tokens.py" --users "$USERS" --out "$TOKENS" || exit 2
HOST="$(echo "$BASE" | sed -E 's#^https?://##; s#[:/].*$##')"
curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 || { echo "서버 health 실패: $BASE"; exit 2; }

say "시작: $SCENARIO, 서버 $BASE, 결과 $OUT"
{ sysctl -n machdep.cpu.brand_string; sysctl -n hw.ncpu; sysctl -n hw.memsize; sw_vers -productVersion; k6 version; } > "$OUT/mac-info.txt" 2>&1
say "기본 지연: /actuator/health 100회"
for _ in $(seq 1 100); do
  curl -s -m 5 -o /dev/null -w '%{time_connect} %{time_total}\n' "$BASE/actuator/health" || echo "fail fail"
  sleep 0.2
done > "$OUT/latency-raw.txt"
python3 - "$OUT/latency-raw.txt" > "$OUT/latency.txt" <<'PY'
import sys
rows = [l.split() for l in open(sys.argv[1]) if l.strip()]
ok = [(float(a) * 1000, float(b) * 1000) for a, b in rows if a != "fail"]
print(f"health {len(rows)}회 중 성공 {len(ok)}회 (ms)")
for i, name in ((0, "time_connect"), (1, "time_total")):
    v = sorted(x[i] for x in ok)
    if v:
        pick = lambda q: v[min(len(v) - 1, int(q * len(v)))]
        print(f"{name} p50 {pick(0.5):.1f} p95 {pick(0.95):.1f} 최대 {v[-1]:.1f}")
PY
tee -a "$SUMMARY" < "$OUT/latency.txt"
# ping은 참고용. Windows 방화벽이 ICMP를 막으면 100% 손실이라 실패해도 계속한다.
ping -c 100 -i 0.2 -t 30 "$HOST" > "$OUT/ping.txt" 2>&1 || say "ping 실패(ICMP 차단일 수 있음), latency.txt를 쓴다"

# 맥 CPU 기록(2초마다). 이 스크립트가 띄운 top과 읽는 쪽만 끈다.
( top -l 0 -s 2 -n 0 | while IFS= read -r line; do
    case "$line" in "CPU usage:"*) echo "$(date +%s) $line" ;; esac
  done ) > "$OUT/mac-cpu.log" &
CPU_PID=$!
cleanup() {
  pkill -P "$CPU_PID" 2>/dev/null
  kill "$CPU_PID" 2>/dev/null
  local hot total
  total=$(wc -l < "$OUT/mac-cpu.log" | tr -d ' ')
  hot=$(awk '{gsub("%","",$0); for(i=1;i<=NF;i++) if($i=="idle") { if ($(i-1)+0 < 20) n++ } } END {print n+0}' "$OUT/mac-cpu.log")
  say "맥 CPU 80% 넘은 표본: $hot / $total (넘은 구간 결과는 믿지 않는다)"
}
trap cleanup EXIT

k6env=(-e "BASE=$BASE" -e "TOKENS=$TOKENS" -e "OUT=$OUT")

s1_stage() {  # 사용자 수, 시간
  k6 run --quiet "${k6env[@]}" -e "USERS=$1" -e "DURATION=$2" -e "LABEL=s1-u$1" -e "SHARE_RATIO=0" -e "ALT_RATIO=$ALT_RATIO" \
    "$FLOW" 2>&1 | tee "$OUT/k6-s1-u$1.log" | tail -1 | tee -a "$SUMMARY"
}
s3_round() {  # 분석 수, 영상 시작 번호
  k6 run --quiet "${k6env[@]}" -e "N=$1" -e "OFFSET=$OFFSET" -e "URLS=$URLS" -e "URL_START=$2" -e "LABEL=s3-n$1" \
    "$HERE/s3_analysis.js" 2>&1 | tee "$OUT/k6-s3-n$1.log" | tail -1 | tee -a "$SUMMARY"
}

case "$SCENARIO" in
  s1)
    for u in $(echo "${STAGES:-10,30,50,75,100,150,200}" | tr ',' ' '); do
      say "S1 ${u}명 $DURATION"; s1_stage "$u" "$DURATION"; sleep "$COOLDOWN"
    done ;;
  s2)
    for u in $(echo "${STAGES:-20,50,100}" | tr ',' ' '); do
      say "S2 ${u}명 동시"
      k6 run --quiet "${k6env[@]}" -e "USERS=$u" -e "CROWD_TRIP=$CROWD_TRIP" -e "LABEL=s2-u$u" "$HERE/s2_crowd.js" 2>&1 \
        | tee "$OUT/k6-s2-u$u.log" | tail -1 | tee -a "$SUMMARY"
      sleep "$COOLDOWN"
    done ;;
  s3)
    start="$URL_START"
    for n in $(echo "${STAGES:-1,2,3,5,8}" | tr ',' ' '); do
      say "S3 분석 ${n}개(영상 ${start}부터)"
      s3_round "$n" "$start"
      start=$((start + n))
      if grep -q "ai_quota=[1-9]" "$OUT/k6-s3-n$n.log"; then say "AI_QUOTA(Gemini 한도) 발생: 다음 회차를 멈추고 매니저에게 알린다"; break; fi
      sleep "$COOLDOWN"
    done ;;
  s4)
    say "S4 S1 50명 $DURATION + 30초 뒤 S3 3개(영상 ${URL_START}부터)"
    s1_stage 50 "$DURATION" &
    S1_PID=$!
    sleep 30
    s3_round 3 "$URL_START"
    wait "$S1_PID" ;;
  *) echo "시나리오는 s1|s2|s3|s4"; exit 2 ;;
esac
say "끝"

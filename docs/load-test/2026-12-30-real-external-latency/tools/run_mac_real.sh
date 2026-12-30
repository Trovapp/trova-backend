#!/usr/bin/env bash
# 가짜 외부 API를 운영 기록 분포에 맞춘 시험(#712) 맥 쪽 실행. 맥 기본 bash 3.2, k6 2.2.0, python3(3.8 이상).
# 지난 시험(2026-12-30-all-features)의 features.js·analyze_features.py·night_signal.py를 고치지 않고 부른다.
# k6는 mix_seeded.js(features.js + 씨앗 고정)로 돈다. 서버(Windows)는 묶음마다 시드부터 새로 뜬다.
#
#   bash run_mac_real.sh --base http://<Windows IP>:18080 --bundle <묶음> [--out <폴더>]   묶음 하나(서버는 미리 up)
#   bash run_mac_real.sh --base http://<Windows IP>:18080 --bundle all [--bundles fixed-1,real-1,...] [--out <폴더>]
#       밤 연속 실행. Windows server_real.py night와 짝이다. 묶음마다 준비 신호를 기다려(최대 30분) 돌리고 끝남 신호를 보낸다.
#
# 묶음(예상 시간은 README 5절)
#   fixed-1, fixed-2  고정 지연 서버. 섞은 흐름 50→100→150→200명, 단계마다 오르는 10초 + 150초        약 11분
#   real-1, real-2    실제 분포 서버. 같은 흐름                                                          약 11분
#   before-1, before-2 실제 분포 서버 + 여행 쓰기를 #714 전으로 되돌린 JAR. 같은 흐름(맥 쪽은 real과 같다)    약 11분
#   s2                실제 분포. 시작 신호 뒤 섞은 흐름 100명 910초. 310~610초 Gemini 10배 느림(서버가 넣음)  약 16분
#   s3                실제 분포. 같은 흐름. 310~610초 Gemini·Google 30%가 429·500(서버가 넣음)              약 16분
#   check*            연습 전용(결과로 쓰지 않음, --bundles로만). 기본 지연 20회 + 섞은 흐름 5명 20초 + 시작 신호
#
# 중단 조건(묶음 하나): 앱 health가 5초 간격 3번 잇달아 실패하면 k6를 멈추고 그 묶음을 끝낸다(ABORT 파일).
# 바깥 호출이 0이 아니면 Windows가 서버를 내리고 다음 준비 신호를 보내지 않으므로 맥은 기다리다 끝난다.
# 토큰: 지난 시험과 같은 격리 시험 전용 공개 값(make_tokens.py)으로 k6가 그때그때 만든다. 토큰 파일을 쓰지 않고 값을 출력하지 않는다.
# 결과: --out(기본 ./out/<시각>-<묶음>)에 cases.jsonl, requests-<경우>.csv.gz, k6-<경우>.log, latency.txt, mac-cpu.log,
#   mac-procs.log, mac-info.txt, summary.txt, start-signal.txt(s2·s3). Windows로 옮겨 analyze_real.py로 합친다.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALL="$HERE/../../2026-12-30-all-features/tools"
BASE="" OUT="" BUNDLE="" SEED=712 BUNDLES="before-1,real-1,fixed-1,fixed-2,real-2,before-2,s2,s3"
M2_STAGES="50:150,100:150,150:150,200:150"
S_STAGES="100:900"

while [ $# -gt 0 ]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --bundles) BUNDLES="$2"; shift 2 ;;
    --bundle) BUNDLE="$2"; shift 2 ;;
    --seed) SEED="$2"; shift 2 ;;
    *) echo "모르는 인수: $1"; exit 2 ;;
  esac
done
[ -n "$BASE" ] && [ -n "$BUNDLE" ] || { echo "--base와 --bundle이 필요합니다"; exit 2; }
command -v k6 >/dev/null || { echo "k6가 없습니다"; exit 2; }
command -v python3 >/dev/null || { echo "python3가 없습니다"; exit 2; }
TEST_JWT_SECRET="$(python3 - "$HERE/../../2026-12-split-machine/reproduce" <<'PY'
import sys
sys.path.insert(0, sys.argv[1])
import make_tokens
s = make_tokens.SECRET
sys.stdout.write(s.decode() if isinstance(s, bytes) else s)
PY
)"
[ -n "$TEST_JWT_SECRET" ] || { echo "make_tokens.py에서 시험 값을 읽지 못했습니다"; exit 2; }
export TEST_JWT_SECRET

if [ "$BUNDLE" = all ]; then
  ROOT="${OUT:-$HERE/out/$(date +%Y%m%d-%H%M%S)-night}"
  mkdir -p "$ROOT"
  nsay() { echo "$(date +%H:%M:%S) [night] $*" | tee -a "$ROOT/night.txt"; }
  nsay "밤 연속 실행 시작: ${BUNDLES}"
  for b in $(echo "$BUNDLES" | tr ',' ' '); do
    if [ -f "$ROOT/.done-$b" ]; then continue; fi
    nsay "${b}: 서버 준비 신호 기다림(최대 30분)"
    got="$(python3 "$ALL/night_signal.py" wait --base "$BASE" --bundles "$BUNDLES" --current "$b" --timeout-s 1800)"
    if [ -z "$got" ]; then nsay "${b}: 준비 신호 없음(30분). 서버가 멈췄거나 바깥 호출로 전체를 멈춤. 밤 실행 끝"; exit 3; fi
    if [ "$got" != "$b" ]; then nsay "${b}: 건너뜀(서버가 ${got}를 먼저 준비함)"; continue; fi
    nsay "${b}: 시작"
    bash "$0" --base "$BASE" --bundle "$b" --out "$ROOT/$b" --seed "$SEED"
    nsay "${b}: 끝(종료 코드 $?). 끝남 신호 $(python3 "$ALL/night_signal.py" done --base "$BASE" --bundle "$b")"
    touch "$ROOT/.done-$b"
  done
  nsay "밤 연속 실행 끝. 결과 폴더 ${ROOT}를 Windows로 옮긴다"
  exit 0
fi

OUT="${OUT:-$HERE/out/$(date +%Y%m%d-%H%M%S)-$BUNDLE}"
mkdir -p "$OUT"
SUMMARY="$OUT/summary.txt"
say() { echo "$(date +%H:%M:%S) [run_mac_real] $*" | tee -a "$SUMMARY"; }
curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 || { echo "서버 health 실패: $BASE"; exit 2; }
RUN_ID="$(date +%s)"

say "시작: 묶음 ${BUNDLE}, 서버 ${BASE}, 씨앗 ${SEED}, 결과 ${OUT}"
{ sysctl -n machdep.cpu.brand_string; sysctl -n hw.ncpu; sysctl -n hw.memsize; sw_vers -productVersion; k6 version; python3 --version; bash --version | head -1; } > "$OUT/mac-info.txt" 2>&1

LAT_N=100
case "$BUNDLE" in check*) LAT_N=20 ;; esac
say "기본 지연: /actuator/health ${LAT_N}회"
for _ in $(seq 1 "$LAT_N"); do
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
( while :; do
    ps -Ao pcpu=,comm= | awk -v t="$(date +%s)" '$1 > 20 {
      n = $2; sub(".*/", "", n)
      if (n !~ /^(k6|python3?|bash|top|curl|WindowServer|kernel_task|mds|mds_stores|mdworker.*|mediaanalysisd|mobileassetd|com\.docker.*|Docker.*|com\.apple\.Virtualization.*|java|node|gradle.*|softwareupdated|backupd)$/) n = "기타"
      printf "%s %s %s\n", t, $1, n }'
    sleep 5
  done ) > "$OUT/mac-procs.log" 2>/dev/null &
PROCS_PID=$!
( fails=0
  while :; do
    if curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200; then fails=0; else fails=$((fails + 1)); fi
    if [ "$fails" -ge 3 ] && [ ! -f "$OUT/ABORT" ]; then
      echo "$(date +%s) 앱 health 3번 잇달아 실패" > "$OUT/ABORT"
      pkill -f "json=$OUT/" 2>/dev/null
    fi
    sleep 5
  done ) &
WATCH_PID=$!
cleanup() {
  kill "$WATCH_PID" 2>/dev/null
  [ -f "$OUT/ABORT" ] && say "중단 조건: $(cat "$OUT/ABORT"). 이 묶음은 여기서 끝"
  pkill -P "$CPU_PID" 2>/dev/null; kill "$CPU_PID" 2>/dev/null
  pkill -P "$PROCS_PID" 2>/dev/null; kill "$PROCS_PID" 2>/dev/null
  local hot total
  total=$(wc -l < "$OUT/mac-cpu.log" | tr -d ' ')
  hot=$(awk '{gsub("%","",$0); for(i=1;i<=NF;i++) if($i=="idle") { if ($(i-1)+0 < 20) n++ } } END {print n+0}' "$OUT/mac-cpu.log")
  say "맥 CPU 80% 넘은 표본: ${hot} / ${total} (넘은 경우는 결과에서 빼고 다시 잰다)"
}
trap cleanup EXIT

run_mix() {
  local label="$1" stages="$2"
  if [ -f "$OUT/ABORT" ]; then say "${label}: 건너뜀(중단 조건)"; return 1; fi
  k6 run --quiet --out "json=$OUT/points-$label.json" -e "BASE=$BASE" -e "LABEL=$label" -e "RUN_ID=$RUN_ID" -e "SEED=$SEED" \
    -e MODE=mix -e "STAGES=$stages" "$HERE/mix_seeded.js" > "$OUT/k6-$label.log" 2>&1
  python3 "$ALL/analyze_features.py" case --points "$OUT/points-$label.json" --label "$label" --out-dir "$OUT" --mode mix | tee -a "$SUMMARY"
}

start_signal() {
  local r
  r="$(python3 "$HERE/signal_start.py" --base "$BASE" --bundle "$1")"
  echo "$r" > "$OUT/start-signal.txt"
  say "시작 신호 ${1}: ${r}"
}

case "$BUNDLE" in
  fixed-*|real-*|before-*)
    say "${BUNDLE}: 섞은 흐름 ${M2_STAGES}(사용자:초, 단계마다 오르는 10초 더함), SSE 연결은 사용자의 60%"
    run_mix "$BUNDLE-ramp" "$M2_STAGES"
    ;;
  s2|s3)
    start_signal "$BUNDLE"
    say "${BUNDLE}: 섞은 흐름 ${S_STAGES}. 서버가 시작 신호를 본 순간부터 310~610초에 상황을 넣는다"
    run_mix "$BUNDLE-100" "$S_STAGES"
    ;;
  check*)
    say "${BUNDLE}: 연습 묶음(결과로 쓰지 않음)"
    start_signal "$BUNDLE"
    run_mix "$BUNDLE-mix" "5:20"
    ;;
  *) say "모르는 묶음: $BUNDLE"; exit 2 ;;
esac

curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 && say "끝난 뒤 앱 health 정상" || say "끝난 뒤 앱 health 실패"
say "끝. 결과 폴더 ${OUT}를 Windows로 옮긴다"

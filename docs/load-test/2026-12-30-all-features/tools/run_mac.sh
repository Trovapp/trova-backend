#!/usr/bin/env bash
# 모든 기능 부하 시험(#700) 맥 쪽 실행. 맥 기본 bash 3.2, k6 2.2.0, python3(3.8 이상)에서 돈다.
# 서버(Windows)는 묶음마다 시드부터 새로 뜬다(묶음끼리 데이터가 섞이지 않게).
#
#   bash run_mac.sh --base http://<Windows IP>:18080 --bundle <묶음> [--out <폴더>] [--vus N]   묶음 하나(서버는 미리 up)
#   bash run_mac.sh --base http://<Windows IP>:18080 --bundle all [--bundles s1,solo-a,...] [--out <폴더>]
#       밤 연속 실행. Windows의 server_all.py night와 짝이다. 묶음마다 서버의 준비 신호를 기다려(최대 30분) 돌리고 끝남 신호를 보낸다
#       (night_signal.py, 앱 포트만 씀). 뒤 묶음이 먼저 준비됐으면 앞 묶음은 건너뛴 것으로 적는다. s4의 사용자 수는 mix 결과에서
#       느려지기 직전 단계로 정한다(analyze_features.py knee, 못 찾으면 가장 큰 단계). 한 묶음이 중단 조건에 걸려도 다음 묶음으로 간다.
#
# 중단 조건(묶음 하나): 앱 health가 5초 간격으로 3번 잇달아 실패하면 돌던 k6를 멈추고 그 묶음을 끝낸다(ABORT 파일).
# 바깥 호출이 0이 아니면 Windows가 서버를 내리고 다음 준비 신호를 보내지 않으므로 맥은 기다리다 끝난다.
#
# 묶음(각 30분 이하, 예상 시간은 README 5절)
#   s1        기본 지연(health 100회) + 기능 23개 낮은 부하(초당 1회 30초, 탈퇴만 10명 한 번)       약 20분
#   solo-a    기능별 단독 부하 앞 절반(60초씩)                                                       약 14분
#   solo-b    기능별 단독 부하 뒤 절반(60초씩)                                                       약 14분
#   burst     쓰기 순간 몰림 6종 × 1초에 100건·300건(S3)                                              약 10분
#   analysis  동시 영상 분석 1·2·3·5·8개                                                               약 12분(최대 25분)
#   mix       섞은 흐름, 사용자 10→25→50→100→150→200명 각 150초(S2)                                  약 17분
#   s4        섞은 흐름 --vus명(기본 50) 대조 240초 → 같은 흐름에 분석 5개를 겹쳐 600초(S4)            약 15분
#   withdraw  탈퇴 10명만(기본 목록에 없음, --bundles로만). s1-withdraw를 따로 다시 잴 때                    약 1분
#   check     연습 전용(결과로 쓰지 않음, 기본 목록에 없음, --bundles로만): home·admin_read 초당 1회 10초씩, 기본 지연 20회   약 1분
#             check2처럼 check로 시작하는 이름은 모두 같은 연습 묶음(묶음 전환 확인용)
#   prod      운영 한도 서버(server_all.py up --limits prod)에서 섞은 흐름 50명 300초 + 분석 3개        약 7분
#
# 토큰: T89·T16과 같은 격리 시험 전용 공개 값(2026-12-split-machine/reproduce/make_tokens.py, 시험 서버에서만 통함, 운영 값 아님)으로
#   k6가 그때그때 만든다(관리자 토큰은 조치 실행의 10분 조건 때문에 요청마다 새로). 토큰 파일을 쓰지 않고 값을 출력하지 않는다.
# 결과: --out(기본 ./out/<시각>-<묶음>)에 cases.jsonl, requests-<경우>.csv.gz, k6-<경우>.log, latency.txt, mac-cpu.log,
#   mac-procs.log, mac-info.txt, summary.txt. Windows로 옮겨 analyze_features.py report --mac <폴더> --server <서버 폴더>.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE="" OUT="" BUNDLE="" VUS=50 COOLDOWN=15 BUNDLES="s1,solo-a,solo-b,burst,analysis,mix,s4,prod"

while [ $# -gt 0 ]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --bundles) BUNDLES="$2"; shift 2 ;;
    --bundle) BUNDLE="$2"; shift 2 ;;
    --vus) VUS="$2"; shift 2 ;;
    --cooldown) COOLDOWN="$2"; shift 2 ;;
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
    got="$(python3 "$HERE/night_signal.py" wait --base "$BASE" --bundles "$BUNDLES" --current "$b" --timeout-s 1800)"
    if [ -z "$got" ]; then nsay "${b}: 준비 신호 없음(30분). 서버가 멈췄거나 바깥 호출로 전체를 멈춤. 밤 실행 끝"; exit 3; fi
    if [ "$got" != "$b" ]; then nsay "${b}: 건너뜀(서버가 ${got}를 먼저 준비함)"; continue; fi
    extra=""
    if [ "$b" = s4 ]; then
      v="$(python3 "$HERE/analyze_features.py" knee --dir "$ROOT/mix" 2>>"$ROOT/night.txt" | tail -1)"
      [ -n "$v" ] || v=50
      extra="--vus $v"
      nsay "s4 사용자 수 ${v}명(mix 결과에서)"
    fi
    nsay "${b}: 시작"
    # shellcheck disable=SC2086
    bash "$0" --base "$BASE" --bundle "$b" --out "$ROOT/$b" $extra
    nsay "${b}: 끝(종료 코드 $?). 끝남 신호 $(python3 "$HERE/night_signal.py" done --base "$BASE" --bundle "$b")"
    touch "$ROOT/.done-$b"
  done
  nsay "밤 연속 실행 끝. 결과 폴더 ${ROOT}를 Windows로 옮긴다"
  exit 0
fi

OUT="${OUT:-$HERE/out/$(date +%Y%m%d-%H%M%S)-$BUNDLE}"
mkdir -p "$OUT"
SUMMARY="$OUT/summary.txt"
say() { echo "$(date +%H:%M:%S) [run_mac] $*" | tee -a "$SUMMARY"; }
curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 || { echo "서버 health 실패: $BASE"; exit 2; }
RUN_ID="$(date +%s)"

say "시작: 묶음 ${BUNDLE}, 서버 ${BASE}, 결과 ${OUT}"
{ sysctl -n machdep.cpu.brand_string; sysctl -n hw.ncpu; sysctl -n hw.memsize; sw_vers -productVersion; k6 version; python3 --version; bash --version | head -1; } > "$OUT/mac-info.txt" 2>&1

LAT_N=100
case "$BUNDLE" in check*) LAT_N=20; COOLDOWN=5 ;; esac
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

# 맥 CPU(2초마다)와 프로그램 기록(5초마다, 한 코어의 20% 넘게 쓴 것만, 측정·운영체제와 무관한 이름은 '기타'로 가림)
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
# 중단 조건 감시: health 5초마다, 3번 잇달아 실패하면 ABORT를 쓰고 이 묶음의 k6를 멈춘다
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

# k6 한 번 + 줄이기. 인수: 이름표, case 인수(따옴표 하나로), k6 -e 인수들...
run_k6() {
  local label="$1" an="$2"
  shift 2
  if [ -f "$OUT/ABORT" ]; then say "${label}: 건너뜀(중단 조건)"; return 1; fi
  k6 run --quiet --out "json=$OUT/points-$label.json" -e "BASE=$BASE" -e "LABEL=$label" -e "RUN_ID=$RUN_ID" "$@" \
    "$HERE/features.js" > "$OUT/k6-$label.log" 2>&1
  # shellcheck disable=SC2086
  python3 "$HERE/analyze_features.py" case --points "$OUT/points-$label.json" --label "$label" --out-dir "$OUT" $an | tee -a "$SUMMARY"
}

# 기능 하나 단독. 발생기가 밀렸으면(빠진 반복·시작 지연) 한 번 다시 잰다. 앞 시도는 cases.jsonl에 남는다.
solo() {
  local label="$1" f="$2" rate="$3" secs="$4" try
  for try in 1 2; do
    say "${label}: ${f} 초당 ${rate}회 ${secs}초"
    run_k6 "$label" "--mode solo --feature $f --rate $rate --duration-s $secs" \
      -e MODE=solo -e "FEATURE=$f" -e "RATE=$rate" -e "DURATION_S=$secs"
    sleep "$COOLDOWN"
    if tail -1 "$SUMMARY" | grep -q "발생기 정상" || [ "$try" = 2 ]; then break; fi
    say "부하 발생기가 정한 시각에 못 보냄: ${label} 다시 잼"
    label="${label}-again"
  done
}

# 기능별 단독 부하 초당 반복 수(한 반복에 요청 1~8개). 읽기 위주 10, 쓰기 4, 무거운 것(외부 API를 기다리거나 AI·사진) 2,
# 관리자 쓰기는 관리자 한도(분당 120) 안에서 1. 정한 근거는 README 5절. 결과를 보고 바꾸지 않는다.
SOLO_A="home:10 places_read:10 trip_read:10 admin_read:5 settings:4 push_reg:4 bookmarks:4 places_edit:4 trip_edit:4 trip_place_edit:4 share:2"
SOLO_B="trip_share:2 video_plan:2 search:2 alternatives:2 photos:2 sse:2 chat:2 drafts:2 replan:2 admin_write:1 auth_exchange:2"
S1_FEATURES="home places_read trip_read admin_read settings push_reg bookmarks places_edit trip_edit trip_place_edit share trip_share video_plan search alternatives photos sse chat drafts replan admin_write auth_exchange"

case "$BUNDLE" in
  s1)
    for f in $S1_FEATURES; do solo "s1-$f" "$f" 1 30; done
    say "s1-admin_once: 관리자 한 번짜리 작업(관리자 744·745)"
    run_k6 s1-admin_once "--mode solo --feature admin_once --rate 1 --duration-s 1" -e MODE=solo -e FEATURE=admin_once -e RATE=1 -e DURATION_S=1
    sleep "$COOLDOWN"
    say "s1-withdraw: 탈퇴 10명(사용자 701~710, 한 번만)"
    # k6 rate는 정수만 받는다. 2026-12-30 밤 측정은 0.25라 이 경우가 시작되지 않았다.
    run_k6 s1-withdraw "--mode solo --feature withdraw --rate 1 --duration-s 10" \
      -e MODE=solo -e FEATURE=withdraw -e RATE=1 -e DURATION_S=10
    ;;
  solo-a|solo-b)
    list="$SOLO_A"; [ "$BUNDLE" = solo-b ] && list="$SOLO_B"
    for fr in $list; do f="${fr%%:*}"; r="${fr##*:}"; solo "solo-$f-$r" "$f" "$r" 60; done
    ;;
  burst)
    for n in 100 300; do
      for b in bookmark_create trip_create crowd_order crowd_memo crowd_add crowd_insert; do
        label="burst-$b-$n"
        for try in 1 2; do
          say "${label}: ${n}건을 1초에"
          run_k6 "$label" "--mode burst --feature $b --n $n" -e MODE=burst -e "BURST=$b" -e "N=$n" -e WINDOW_MS=1000
          sleep 20  # 서버의 DB 스냅숏(5초마다)이 몰림 뒤 행 수·순서 값을 잡을 시간
          if tail -1 "$SUMMARY" | grep -q "발생기 정상" || [ "$try" = 2 ]; then break; fi
          say "부하 발생기가 정한 시각에 못 보냄: ${label} 다시 잼"; label="${label}-again"
        done
      done
    done
    ;;
  withdraw)
    say "withdraw: 탈퇴 10명(사용자 701~710, 한 번만). 2026-12-30 밤에 재지 못한 경우를 따로 잰다"
    run_k6 withdraw "--mode solo --feature withdraw --rate 1 --duration-s 10" \
      -e MODE=solo -e FEATURE=withdraw -e RATE=1 -e DURATION_S=10
    ;;
  analysis)
    for n in 1 2 3 5 8; do
      say "analysis-$n: 영상 분석 ${n}개를 동시에 시작해 끝날 때까지"
      run_k6 "analysis-$n" "--mode analysis --n $n" -e MODE=analysis -e "N=$n"
      sleep 20
    done
    ;;
  mix)
    say "mix: 사용자 10→25→50→100→150→200명, 단계마다 오르는 10초 + 150초, SSE 연결은 사용자의 60%"
    run_k6 mix-ramp "--mode mix" -e MODE=mix -e "STAGES=10:150,25:150,50:150,100:150,150:150,200:150"
    ;;
  s4)
    say "s4 대조: 섞은 흐름 ${VUS}명 240초(분석 없음)"
    run_k6 "s4-control-$VUS" "--mode mix" -e MODE=mix -e "STAGES=$VUS:240"
    sleep 30
    say "s4: 섞은 흐름 ${VUS}명 600초, 120초 뒤 영상 분석 5개 동시 시작"
    run_k6 "s4-analysis-$VUS" "--mode mix" -e MODE=mix -e "STAGES=$VUS:600" -e ANALYSIS_N=5 -e ANALYSIS_AT_S=120
    ;;
  check*)
    say "${BUNDLE}: 연습 묶음(결과로 쓰지 않음)"
    solo "${BUNDLE}-home" home 1 10
    solo "${BUNDLE}-admin_read" admin_read 1 10
    ;;
  prod)
    say "prod: 운영 한도 서버. 섞은 흐름 50명 300초, 60초 뒤 분석 3개"
    run_k6 prod-mix-50 "--mode mix" -e MODE=mix -e "STAGES=50:300" -e ANALYSIS_N=3 -e ANALYSIS_AT_S=60
    ;;
  *) say "모르는 묶음: $BUNDLE"; exit 2 ;;
esac

curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE/actuator/health" | grep -q 200 && say "끝난 뒤 앱 health 정상" || say "끝난 뒤 앱 health 실패"
say "끝. 결과 폴더 ${OUT}를 Windows로 옮긴다"

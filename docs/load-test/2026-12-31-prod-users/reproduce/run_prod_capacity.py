#!/usr/bin/env python3
"""T107 운영 부하 시험: ADR 0076(#658) 배포 뒤 운영이 웹 흐름으로 내는 숫자. 표준 라이브러리만 쓴다.

12월 15일 T91 run_prod_capacity.py를 복사해 고쳤다. 방법(흐름·터널·샘플러·판정·즉시 중단)은 12월 15일 2차와 같고, 바꾼 점은:
- Windows 노트북(PowerShell, python)에서 돈다: psql·k6 위치 찾기, KST는 고정 +09:00(Windows에 tz 자료가 없어도 됨),
  ssh·psql·k6와 주고받는 글은 UTF-8, 서버로 보내는 샘플러는 줄바꿈이 LF로만 가게 바이트로 보낸다,
  k6 중단은 Windows에서 CTRL_BREAK(새 프로세스 묶음)로 보낸다(k6는 이를 SIGINT처럼 받아 요약을 쓴다).
- 구간을 A·B·C로 고정했다(README "구간"). 대안 찾기 0, Google 상한 1(시작 뒤 1건이면 즉시 중단)은 바꿀 수 없게 상수로 뒀다.
- B는 A 결과가 조건(100명 오류 0, 남은 메모리 최저가 12월 15일 2차 최저 이상)을 만족할 때만 시작한다.
- 503 거절 사유: 응답 본문은 사유와 상관없이 같다(code SERVER_BUSY). 사유는 서버 지표 카운터에만 있으므로
  구간 앞뒤로 서버 안 127.0.0.1:8080/actuator/prometheus의 trova_admission_rejected_total{reason}·
  trova_heavy_rejected_total{lane,reason}을 ssh로 읽어 차이를 남긴다.
- report: 홈 요청 8개 요청별 중앙값·p95, 단계별 p95·오류율과 12월 15일 2차 비교, 503 사유별, B 판단용 남은 메모리.

usage (Windows PowerShell, 레포 루트에서):
  python <이 파일> precheck --env-file <운영 DB 환경 파일>
  python <이 파일> seed     --env-file <운영 DB 환경 파일>
  python <이 파일> run      --segment A|B|C --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버>
                            --public-base https://<운영 서버> --private <레포 밖 임시 폴더> [--out <결과 폴더>]
  python <이 파일> gate-b   [--a-out <구간 A 결과 폴더>] [--baseline <12월 15일 raw-web>]
  python <이 파일> report   --out <결과 폴더> [--baseline <12월 15일 raw-web>] [--no-write]
  python <이 파일> cleanup  --env-file <운영 DB 환경 파일>
  python <이 파일> verify-cleanup --env-file <운영 DB 환경 파일>
  python <이 파일> selftest-k6 --out <레포 밖 임시 폴더>     (운영에 닿지 않음: 닫힌 로컬 포트로 5초)
"""
import argparse
import base64
import csv
import glob
import gzip
import io
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
sys.path.insert(0, str(HERE))
import prod_db  # noqa: E402

IS_WIN = os.name == 'nt'
# 한국은 서머타임이 없어 고정 +09:00이면 된다. Windows 파이썬에는 zoneinfo용 tz 자료가 없을 수 있다.
KST = timezone(timedelta(hours=9), 'KST')
STAGE_SECONDS = 180
JOB_WAIT_CAP = 300
TIMEOUT_LIMIT = 0.01
MEM_AVAIL_MIN_KIB = 80 * 1024
SWAP_DROP_MAX_KIB = 200 * 1024
GEMINI_MAX_ATTEMPTS = int(os.environ.get('GEMINI_CAP', '150'))
# 이번 달은 Google을 쓰지 않는다(매니저 지시 2026-12-25). 시작 뒤 google-places 호출이 1건이라도 보이면 즉시 중단.
GOOGLE_MAX_CALLS = int(os.environ.get('GOOGLE_CAP', '1'))
ALT_RATIO = float(os.environ.get('ALT_RATIO', '0'))
TUNNEL_PORT = 18080
FLOW_USERS = prod_db.FLOW_USERS
SHARE_USERS = prod_db.SHARE_USERS
CLASSES = ['ok', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout']
STEPS = ['home', 'trip', 'place_detail', 'photo', 'memo', 'order', 'gap', 'alternatives', 'share', 'pending']
# flow.js HOME과 같은 순서·이름
HOME_REQUESTS = [('me', 'GET /api/auth/me'), ('consent', 'GET /api/me/analytics-consent'), ('notifications', 'GET /api/notifications'),
                 ('bookmarks', 'GET /api/bookmarks'), ('trips', 'GET /api/trips'), ('drafts', 'GET /api/trip-drafts/auto'),
                 ('places', 'GET /api/places'), ('pending', 'GET /api/places/pending')]
CG = '/sys/fs/cgroup/system.slice/trova-backend.service'
BASELINE = HERE.parents[1] / '2026-12-15-prod-capacity' / 'raw-web'

# 구간(README "구간", 측정 전 고정). 단계당 180초, 대안 찾기 0, 방문 시각 없음, Google 상한 1은 모든 구간 공통.
SEGMENTS = {
    'D': {'stages': [100, 125, 150, 175], 'analyses': 0, 'cooldown': 30, 'out': 'raw-d', 'label': 'd'},
    'F': {'stages': [50, 75, 90], 'analyses': 0, 'cooldown': 30, 'out': 'raw-f', 'label': 'f'},
    'E': {'stages': [50], 'analyses': 3, 'cooldown': 0, 'out': 'raw-e', 'label': 'e'},
    'A': {'stages': [10, 50, 100], 'analyses': 0, 'cooldown': 30, 'out': 'raw-a', 'label': 'a'},
    'B': {'stages': [200], 'analyses': 0, 'cooldown': 0, 'out': 'raw-b', 'label': 'b'},
    'C': {'stages': [50], 'analyses': 3, 'cooldown': 0, 'out': 'raw-c', 'label': 'c'},
}

MINT = r'''
import base64, hashlib, hmac, json, sys, time
secret = None
for line in open('/opt/trova-backend/.env', encoding='utf-8'):
    if line.startswith('JWT_SECRET='):
        secret = line.split('=', 1)[1].strip().strip('"').strip("'")
b64 = lambda v: base64.urlsafe_b64encode(v).rstrip(b'=').decode()
now = int(time.time())
out = []
for row in json.load(sys.stdin):
    head = b64(b'{"alg":"HS256","typ":"JWT"}') + '.' + b64(json.dumps({'sub': str(row['userId']), 'iat': now, 'exp': now + 4 * 3600}).encode())
    out.append({'n': row['n'], 'token': head + '.' + b64(hmac.new(secret.encode(), head.encode(), hashlib.sha256).digest()), 'tripId': row['tripId']})
print(json.dumps(out))
'''

# 서버에서 2초마다 한 줄(12월 15일과 같음). 필드: 시각 | /proc/stat cpu 줄 | MemAvailable SwapTotal SwapFree(KiB) | 서비스 cgroup 메모리(B) CPU(µs)
# | java PID 재시작 수 상태 RSS(KiB) | sshd 전체 CPU 틱 | caddy CPU 틱 | 분석 파이썬 수 RSS 합(KiB) | pswpin pswpout
SAMPLER = r'''
CG=%s
i=0
while :; do
  if [ $((i %% 5)) -eq 0 ]; then
    pid=$(systemctl show trova-backend -p MainPID --value); nr=$(systemctl show trova-backend -p NRestarts --value)
    act=$(systemctl is-active trova-backend)
  fi
  i=$((i+1))
  t=$(date +%%s.%%N | cut -c1-14)
  cpu=$(head -1 /proc/stat | cut -d" " -f3-)
  mem=$(awk '/^(MemAvailable|SwapTotal|SwapFree):/{printf "%%s ", $2}' /proc/meminfo)
  cgm=$(cat $CG/memory.current 2>/dev/null || echo 0); cgc=$(awk '/usage_usec/{print $2}' $CG/cpu.stat 2>/dev/null || echo 0)
  jrss=$(awk '/VmRSS/{print $2}' /proc/$pid/status 2>/dev/null || echo 0)
  sshd=$(for p in $(pgrep sshd); do cut -d" " -f14,15 /proc/$p/stat 2>/dev/null; done | awk '{s+=$1+$2} END{print s+0}')
  caddy=$(for p in $(pgrep -x caddy); do cut -d" " -f14,15 /proc/$p/stat 2>/dev/null; done | awk '{s+=$1+$2} END{print s+0}')
  py=$(ps -eo rss=,args= | grep -E "python3? .*(pipeline-test|run_pipeline|extract_places)" | grep -v grep | awk '{n++; s+=$1} END {print n+0, s+0}')
  swp=$(awk '/^(pswpin|pswpout) /{printf "%%s ", $2}' /proc/vmstat)
  echo "S|$t|$cpu|$mem|$cgm $cgc|$pid $nr $act $jrss|$sshd|$caddy|$py|$swp"
  sleep 2
done
''' % CG

# 서버 안에서 지표를 읽어 거절 카운터 줄만 돌려준다(전체 약 500KB를 노트북으로 보내지 않게).
REJECTED_CMD = ("curl -s -m 20 http://127.0.0.1:8080/actuator/prometheus"
                " | grep -E '^trova_(admission|heavy)_rejected_total' || true")
REJ_RE = re.compile(r'^(trova_admission_rejected_total|trova_heavy_rejected_total)\{([^}]*)\}\s+(\S+)')


def now_kst():
    return datetime.now(KST).strftime('%Y-%m-%d %H:%M:%S')


def log(msg):
    print(f'[{datetime.now(KST).strftime("%H:%M:%S")}] {msg}', flush=True)


def find_k6():
    """K6 환경 변수 → PATH → winget 설치 위치 → 레포 build/tools/k6(무료 zip을 푼 곳, git에 넣지 않음)."""
    found = [os.environ.get('K6'), shutil.which('k6'), r'C:\Program Files\k6\k6.exe']
    found += sorted(glob.glob(str(REPO / 'build' / 'tools' / 'k6' / '*' / 'k6.exe')), reverse=True)
    for candidate in found:
        if candidate and os.path.exists(candidate):
            return candidate
    raise RuntimeError('k6를 찾지 못함(K6 환경 변수 또는 reproduce/README.md "준비")')


# ---------- 판정·중단 조건(순수 함수: selftest.py가 가짜 값으로 확인) ----------

def local_stop(r, base_row):
    """서버 샘플로 보는 즉시 중단 조건. 걸리면 이유, 아니면 None."""
    if not r or not base_row:
        return None
    if r['availKiB'] < MEM_AVAIL_MIN_KIB:
        return f'남은 메모리 {r["availKiB"] // 1024}MiB < 80MiB'
    if base_row['swapFreeKiB'] - r['swapFreeKiB'] > SWAP_DROP_MAX_KIB:
        return f'swap 사용이 단계 시작보다 {(base_row["swapFreeKiB"] - r["swapFreeKiB"]) // 1024}MiB 늘어남'
    if r['pid'] != base_row['pid'] or r['restarts'] != base_row['restarts'] or r['active'] != 'active':
        return f'앱 종료·재시작(pid {base_row["pid"]}→{r["pid"]}, 재시작 {base_row["restarts"]}→{r["restarts"]}, {r["active"]})'
    return None


def external_stop(gemini, google):
    """외부 호출로 보는 즉시 중단 조건(Gemini 429 1건·시도 150, Google 1건)."""
    if gemini:
        if gemini['c429']:
            return f'Gemini 429·RESOURCE_EXHAUSTED {gemini["c429"]}건'
        if gemini['attempts'] >= GEMINI_MAX_ATTEMPTS:
            return f'Gemini 시도 합계 {gemini["attempts"]} ≥ {GEMINI_MAX_ATTEMPTS}'
    if google and max(google['calls'], google['attempts']) >= GOOGLE_MAX_CALLS:
        return f'Google 장소 호출 {max(google["calls"], google["attempts"])}건(이번 달 Google 0회 원칙, 상한 {GOOGLE_MAX_CALLS})'
    return None


def is_app_down(reason):
    return bool(reason) and (reason.startswith('앱 종료') or reason.startswith('health'))


def precheck_verdict(pre, seeded):
    """시작 조건. seeded=False(시드 전): 이번 시험 계정(loadtest-t107) 0. seeded=True(run 시작): loadtest-t107이 215명이어야 한다.
    다른 시험 계정(provider loadtest 등)은 12월 15일 도구처럼 시작을 막지 않는다. precheck_warnings가 알린다."""
    fails = []
    if pre.get('jobs_in_progress') != '0':
        fails.append(f'진행 중인 분석 {pre.get("jobs_in_progress")}건')
    lt107 = int(pre.get('loadtest_t107_users') or -1)
    want = FLOW_USERS + SHARE_USERS if seeded else 0
    if lt107 != want:
        fails.append(f't107 테스트 계정 {lt107}명, {want}명이어야 함' + ('' if seeded else '(먼저 cleanup)'))
    if int(pre.get('cached_place_pool') or 0) < prod_db.MIN_PLACE_POOL:
        fails.append(f'캐시 있는 장소 {pre.get("cached_place_pool")}곳 < {prod_db.MIN_PLACE_POOL}')
    return fails


VERIFY_CLEANUP_SHOW_ONLY = ('now_kst', 'jobs_in_progress', 'loadtest_users')


def precheck_warnings(pre):
    """시작은 막지 않는 알림. 이번 시험 계정이 아닌 테스트 계정이 남아 있으면 한 줄 낸다."""
    other = int(pre.get('loadtest_users') or 0) - int(pre.get('loadtest_t107_users') or 0)
    return [f'경고: 다른 시험 테스트 계정 {other}명이 남아 있음(지우지 않고 시작함)'] if other > 0 else []


def judge(row):
    """버틴다 기준(12월 15일과 같음): 앱 종료·재시작 0, 5xx(503 제외) 0, 응답 없음 1% 미만(SSE 제외), 분석 실패 0."""
    fails = []
    f = row['flow']
    if f.get('missing'):
        return ['k6 결과 파일 없음']
    s = row['server_all']
    if s.get('inactive_samples') or len(s.get('pids') or []) > 1 or len(s.get('restarts') or []) > 1:
        fails.append(f'앱 종료·재시작(pid {s.get("pids")}, 재시작 수 {s.get("restarts")})')
    share_5xx = sum(1 for x in row['shares'] if x['status'] >= 500 and x['status'] != 503)
    share_tmo = sum(1 for x in row['shares'] if x['status'] == 0)
    c5xx = f['c5xx'] + f['sse_bad'].get('c5xx', 0) + share_5xx
    if c5xx:
        fails.append(f'5xx {c5xx}건')
    reqs = f['requests'] + len(row['shares'])
    tmo = f['timeout'] + share_tmo
    if not reqs:
        fails.append('요청 0건')
    elif tmo / reqs >= TIMEOUT_LIMIT:
        fails.append(f'응답 없음 {tmo}/{reqs}건({tmo / reqs:.2%})')
    bad = [j for j in row['jobs'] if j['status'] == 'FAILED']
    if bad:
        fails.append(f'분석 실패 {len(bad)}건: ' + ', '.join(j['error'][:60] for j in bad))
    if row['job_wait_capped']:
        fails.append(f'분석 {sum(1 for j in row["jobs"] if j["status"] not in ("DONE", "FAILED"))}건이 {JOB_WAIT_CAP}초 안에 안 끝남'
                     f'(접수 {len(row["jobs"])}/{row["analyses"]})')
    if row['analyses'] and len(row['jobs']) < row['analyses']:
        fails.append(f'분석 접수 {len(row["jobs"])}/{row["analyses"]}건(공유 응답 {[x["status"] for x in row["shares"]]})')
    return fails


def error_count(f):
    """오류 = 흐름 요청 중 2xx·3xx가 아닌 것 전부(4xx·429·503·5xx·응답 없음) + SSE가 일찍 끝나며 받은 오류 상태."""
    if not f or f.get('missing'):
        return None
    sse = sum(v for k, v in (f.get('sse_bad') or {}).items() if k != 'ok')
    return (f.get('requests') or 0) - (f.get('ok') or 0) + sse


def error_rate(f):
    n = error_count(f)
    reqs = (f or {}).get('requests') or 0
    return None if n is None or not reqs else n / reqs


def gate_b(a_meta, baseline_min_mib):
    """구간 B(200명)를 돌려도 되는지. 돌리면 안 되는 이유 목록(빈 목록이면 돌려도 됨)."""
    if not a_meta:
        return ['구간 A 결과(meta.json)가 없음']
    st = next((s for s in a_meta.get('stages', []) if s.get('users') == 100), None)
    if not st:
        return ['구간 A에 100명 단계 결과가 없음' + (f'(멈춤: {a_meta.get("stopped")})' if a_meta.get('stopped') else '')]
    fails = []
    if not st.get('passed'):
        fails.append('구간 A 100명 판정 실패: ' + '; '.join(st.get('fails', []) + ([st['stop_condition']] if st.get('stop_condition') else [])))
    n = error_count(st.get('flow'))
    if n is None:
        fails.append('구간 A 100명 k6 결과 없음')
    elif n:
        fails.append(f'구간 A 100명 오류 {n}건')
    mem = (st.get('server_all') or {}).get('mem_avail_min_mib')
    if mem is None or baseline_min_mib is None:
        fails.append(f'남은 메모리 비교 불가(A 100명 {mem}, 12월 15일 2차 {baseline_min_mib})')
    elif mem < baseline_min_mib:
        fails.append(f'구간 A 100명 남은 메모리 최저 {mem}MiB < 12월 15일 2차 최저 {baseline_min_mib}MiB')
    return fails


def parse_rejected(text):
    """/actuator/prometheus 줄에서 거절 카운터를 'admission/<reason>', 'heavy/<lane>/<reason>' 키로 모은다. 줄이 없으면 None."""
    out = {}
    for line in (text or '').splitlines():
        m = REJ_RE.match(line.strip())
        if not m:
            continue
        labels = dict(re.findall(r'(\w+)="([^"]*)"', m.group(2)))
        if m.group(1).startswith('trova_admission'):
            key = f'admission/{labels.get("reason", "?")}'
        else:
            key = f'heavy/{labels.get("lane", "?")}/{labels.get("reason", "?")}'
        try:
            out[key] = out.get(key, 0) + float(m.group(3))
        except ValueError:
            continue
    return out or None


def diff_rejected(before, after):
    """구간 앞뒤 카운터 차이. 읽지 못했으면 unavailable, 앱이 재시작해 카운터가 0부터 다시 셌으면 reset을 붙인다."""
    if before is None or after is None:
        return {'unavailable': True}
    d = {k: after.get(k, 0) - before.get(k, 0) for k in sorted(set(before) | set(after))}
    res = {k: int(round(max(v, 0))) for k, v in d.items()}
    if any(v < 0 for v in d.values()):
        res['reset'] = True
    return res


REASON_NAMES = [('admission/queue_full', '대기 줄 가득(queue_full)'), ('admission/wait_timeout', '대기 시간 초과(wait_timeout)'),
                ('admission/interrupted', '대기 중 끊김(interrupted)')]


def reason_columns(diff):
    """503 사유 표 한 줄: 입장 제한 세 사유, 무거운 경로(lane별), 서버 합계."""
    if not diff or diff.get('unavailable'):
        return None
    adm = [diff.get(k, 0) for k, _ in REASON_NAMES]
    heavy = {k[len('heavy/'):]: v for k, v in diff.items() if k.startswith('heavy/') and v}
    return {'admission': adm, 'heavy': heavy, 'total': sum(adm) + sum(heavy.values()), 'reset': bool(diff.get('reset'))}


def samples_mem_min(path):
    """12월 15일 2차 원본 샘플에서 단계(label stage-*) 동안의 남은 메모리 최저(MiB)를 직접 계산한다. (전체 최저, 단계별)"""
    per = {}
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            r = json.loads(line)
            lab = r.get('label', '')
            if lab.startswith('stage-') and 'availKiB' in r:
                per[lab] = min(per.get(lab, r['availKiB']), r['availKiB'])
    if not per:
        return None, {}
    return round(min(per.values()) / 1024, 1), {k: round(v / 1024, 1) for k, v in sorted(per.items())}


# ---------- 운영 DB ----------

def query(env_file, sql):
    """읽기 전용 트랜잭션으로 SQL을 실행하고 줄마다 '|'로 나눈 값을 돌려준다."""
    reason = prod_db.check_sql(sql)
    if reason:
        raise RuntimeError(reason)
    code, out, err = prod_db.psql(env_file, ['-X', '-q', '-v', 'ON_ERROR_STOP=1', '-A', '-t', '-F', '|'], prod_db.wrap(sql), timeout=60)
    if code != 0:
        raise RuntimeError('운영 DB 읽기 실패: ' + err.strip()[:300])
    return [line.split('|') for line in out.splitlines() if line.strip()]


def precheck_values(env_file):
    sql = (HERE / 'sql' / 'precheck.sql').read_text(encoding='utf-8')
    return {r[0]: r[1] for r in query(env_file, sql) if len(r) >= 2}


def gemini_since(env_file, t0):
    rows = query(env_file, f"""select count(*), coalesce(sum(coalesce(attempts,1)),0),
        count(*) filter (where error_message ilike '%429%' or error_message ilike '%RESOURCE_EXHAUSTED%'),
        count(*) filter (where coalesce(attempts,1) > 1), count(*) filter (where not success)
        from api_call_logs where provider = 'gemini' and created_at >= '{t0}'""")
    c = rows[0]
    return {'calls': int(c[0]), 'attempts': int(c[1]), 'c429': int(c[2]), 'retried': int(c[3]), 'failed': int(c[4])}


def google_since(env_file, t0):
    rows = query(env_file, f"""select count(*), coalesce(sum(coalesce(attempts,1)),0), count(*) filter (where not success)
        from api_call_logs where provider = 'google-places' and created_at >= '{t0}'""")
    c = rows[0]
    return {'calls': int(c[0]), 'attempts': int(c[1]), 'failed': int(c[2])}


def calls_by_provider(env_file, t0, t1):
    rows = query(env_file, f"""select provider, operation, count(*), coalesce(sum(coalesce(attempts,1)),0),
        count(*) filter (where not success) from api_call_logs where created_at >= '{t0}' and created_at < '{t1}'
        group by provider, operation order by provider, operation""")
    return [{'provider': r[0], 'operation': r[1], 'calls': int(r[2]), 'attempts': int(r[3]), 'failed': int(r[4])} for r in rows]


def jobs_of(env_file, user_ids):
    if not user_ids:
        return []
    ids = ','.join(str(int(u)) for u in user_ids)
    rows = query(env_file, f"""select id, user_id, status, coalesce(analysis_status,''),
        round(extract(epoch from (updated_at - created_at))::numeric, 1), left(coalesce(error_message,''), 120), source_url
        from processing_jobs where user_id in ({ids}) order by id""")
    return [{'id': int(r[0]), 'userId': int(r[1]), 'status': r[2], 'analysis': r[3], 'secs': float(r[4] or 0),
             'error': r[5], 'url': r[6]} for r in rows]


# ---------- 서버(ssh) ----------

class Ssh:
    def __init__(self, key, host):
        self.key, self.host = os.path.expanduser(key), host

    def base(self):
        return [shutil.which('ssh') or 'ssh', '-i', self.key, '-o', 'ConnectTimeout=15', '-o', 'ServerAliveInterval=10', '-o', 'BatchMode=yes']

    def run(self, cmd, **kw):
        return subprocess.run(self.base() + [self.host, cmd], capture_output=True, encoding='utf-8', errors='replace', **kw)

    def popen(self, cmd, **kw):
        return subprocess.Popen(self.base() + [self.host, cmd], **kw)


def mint_tokens(ssh, env_file, private):
    code, out, err = prod_db.psql(env_file, ['-X', '-q', '-A', '-t'], prod_db.wrap(prod_db.IDS), timeout=60)
    if code != 0:
        raise RuntimeError('테스트 계정 id 읽기 실패: ' + err.strip()[:300])
    ids = json.loads(out.strip() or '[]')
    if len(ids) != FLOW_USERS + SHARE_USERS or any(i['n'] <= FLOW_USERS and not i['tripId'] for i in ids):
        raise RuntimeError(f'테스트 계정이 {len(ids)}명이라 시작하지 않음(seed 먼저)')
    script = base64.b64encode(MINT.encode()).decode()
    minted = ssh.run(f'sudo python3 -c "$(echo {script} | base64 -d)"', input=json.dumps(ids), timeout=60)
    if minted.returncode != 0:
        raise RuntimeError('서버에서 토큰을 만들지 못함: ' + minted.stderr.strip()[:200])
    rows = json.loads(minted.stdout)
    private.mkdir(parents=True, exist_ok=True)
    os.chmod(private, 0o700)  # Windows에서는 효과가 거의 없다. 폴더를 레포 밖 사용자 폴더에 두는 것으로 막는다
    flow = private / 'flow-tokens.json'
    flow.write_text(json.dumps([x for x in rows if x['n'] <= FLOW_USERS]), encoding='utf-8')
    os.chmod(flow, 0o600)
    share = [x for x in rows if x['n'] > FLOW_USERS]
    users = {x['n']: x['userId'] for x in ids}
    return flow, share, users


class Tunnel:
    def __init__(self, ssh):
        self.ssh, self.p = ssh, None

    def open(self):
        self.p = subprocess.Popen(self.ssh.base() + ['-N', '-o', 'ExitOnForwardFailure=yes',
                                                     '-L', f'127.0.0.1:{TUNNEL_PORT}:127.0.0.1:8080', self.ssh.host],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(30):
            if health(f'http://127.0.0.1:{TUNNEL_PORT}'):
                return
            time.sleep(1)
        self.close()
        raise RuntimeError('터널이 열리지 않음')

    def close(self):
        if self.p and self.p.poll() is None:
            self.p.terminate()
            try:
                self.p.wait(10)
            except subprocess.TimeoutExpired:
                self.p.kill()
        self.p = None


def health(base):
    try:
        with urllib.request.urlopen(f'{base}/actuator/health', timeout=10) as r:
            return json.load(r).get('status') == 'UP'
    except Exception:
        return False


class Sampler(threading.Thread):
    """서버에서 2초마다 도는 표본 루프를 ssh 하나로 띄우고 줄을 읽는다(샘플마다 ssh를 새로 열지 않음)."""

    def __init__(self, ssh, path):
        super().__init__(daemon=True)
        self.ssh, self.path, self.rows, self.label = ssh, path, [], 'idle'
        self.p = None

    def run(self):
        # 바이트로 보낸다. 글자 모드로 쓰면 Windows가 줄 끝을 CRLF로 바꿔 서버 bash가 깨진다.
        self.p = self.ssh.popen('bash -s', stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.p.stdin.write(SAMPLER.replace('\r', '').encode('utf-8'))
        self.p.stdin.close()
        with open(self.path, 'a', encoding='utf-8', newline='\n') as f:
            for line in io.TextIOWrapper(self.p.stdout, encoding='utf-8', errors='replace'):
                row = parse_sample(line, self.label)
                if row:
                    self.rows.append(row)
                    f.write(json.dumps(row) + '\n')
                    f.flush()

    def stop(self):
        if self.p and self.p.poll() is None:
            self.p.terminate()

    def latest(self):
        return self.rows[-1] if self.rows else None

    def window(self, t0, t1):
        return [r for r in self.rows if t0 <= r['t'] <= t1]


def parse_sample(line, label):
    parts = line.strip().split('|')
    if len(parts) != 10 or parts[0] != 'S':
        return None
    try:
        cpu = [int(x) for x in parts[2].split()]
        mem = [int(x) for x in parts[3].split()]
        cg = parts[4].split()
        java = parts[5].split()
        py = parts[8].split()
        swp = [int(x) for x in parts[9].split()]
        return {'t': float(parts[1]), 'label': label, 'cpu': cpu, 'availKiB': mem[0], 'swapTotalKiB': mem[1], 'swapFreeKiB': mem[2],
                'cgMem': int(cg[0]), 'cgCpuUs': int(cg[1]), 'pid': java[0], 'restarts': java[1], 'active': java[2],
                'javaRssKiB': int(java[3]) if len(java) > 3 and java[3].isdigit() else 0,
                'sshdTicks': int(parts[6]), 'caddyTicks': int(parts[7]), 'pyCount': int(py[0]), 'pyRssKiB': int(py[1]),
                'pswpin': swp[0], 'pswpout': swp[1]}
    except (ValueError, IndexError):
        return None


def server_window(rows):
    """한 구간의 서버 지표. CPU는 /proc/stat 차이(전체 대비 %), java·sshd·caddy는 코어 수(1.0 = vCPU 하나 꽉 참)."""
    if len(rows) < 2:
        return {}
    a, b = rows[0], rows[-1]
    secs = b['t'] - a['t']
    d = [y - x for x, y in zip(a['cpu'], b['cpu'])]
    total = sum(d[:8]) or 1
    idle = d[3] + d[4]
    return {'seconds': round(secs, 1), 'samples': len(rows),
            'cpu_busy_pct': round(100 * (total - idle) / total, 1), 'cpu_iowait_pct': round(100 * d[4] / total, 1),
            'cpu_steal_pct': round(100 * d[7] / total, 1),
            'java_cores': round((b['cgCpuUs'] - a['cgCpuUs']) / 1e6 / secs, 3),
            'sshd_cores': round((b['sshdTicks'] - a['sshdTicks']) / 100 / secs, 3),
            'caddy_cores': round((b['caddyTicks'] - a['caddyTicks']) / 100 / secs, 3),
            'mem_avail_min_mib': round(min(r['availKiB'] for r in rows) / 1024, 1),
            'swap_free_min_mib': round(min(r['swapFreeKiB'] for r in rows) / 1024, 1),
            'swap_used_max_mib': round(max(r['swapTotalKiB'] - r['swapFreeKiB'] for r in rows) / 1024, 1),
            'service_mem_max_mib': round(max(r['cgMem'] for r in rows) / 1048576, 1),
            'java_rss_max_mib': round(max(r['javaRssKiB'] for r in rows) / 1024, 1),
            'python_max': max(r['pyCount'] for r in rows),
            'pswpin': b['pswpin'] - a['pswpin'], 'pswpout': b['pswpout'] - a['pswpout'],
            'pids': sorted({r['pid'] for r in rows}), 'restarts': sorted({r['restarts'] for r in rows}),
            'inactive_samples': sum(1 for r in rows if r['active'] != 'active')}


# ---------- k6 ----------

def metric_val(m, name, field):
    """k6 요약의 지표 값. 12월 15일(k6 0.x)은 metrics[이름].values[필드]다. 값 묶음이 없으면 지표 바로 아래에서 찾는다."""
    x = m.get(name) or {}
    v = x.get('values', x)
    return v.get(field) if isinstance(v, dict) else None


def k6_metrics(path):
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding='utf-8')).get('metrics', {})


def k6_values(path):
    m = k6_metrics(path)
    if m is None:
        return {'missing': True}

    def val(name, field):
        return metric_val(m, name, field)

    row = {'requests': sum(val('n_' + c, 'count') or 0 for c in CLASSES), 'p50_ms': val('lat_all', 'med'),
           'p95_ms': val('lat_all', 'p(95)'), 'p99_ms': val('lat_all', 'p(99)'), 'max_ms': val('lat_all', 'max'),
           'retry_after': val('n_retry_after', 'count') or 0, 'sessions': val('n_sessions', 'count') or 0,
           'sse_held': val('n_sse_held', 'count') or 0, 'sse_bad': {c: val('n_sse_' + c, 'count') or 0 for c in CLASSES},
           'status0_timeout': val('n_status0_timeout', 'count'), 'status0_other': val('n_status0_other', 'count')}
    for c in CLASSES:
        row[c] = val('n_' + c, 'count') or 0
    row['by_step'] = {s: {'p95_ms': val('lat_' + s, 'p(95)'), 'med_ms': val('lat_' + s, 'med'),
                          'count': sum(val(f'n_{s}_{c}', 'count') or 0 for c in CLASSES),
                          **{c: val(f'n_{s}_{c}', 'count') or 0 for c in CLASSES}} for s in STEPS}
    row['home_by_req'] = home_values(m)
    return row


def home_values(m):
    """홈 요청 8개 요청별 값. 지표가 없으면(12월 15일 원본) None."""
    if m is None or not any(('lat_home_' + k) in m for k, _ in HOME_REQUESTS):
        return None
    return {k: {'count': sum(metric_val(m, f'n_home_{k}_{c}', 'count') or 0 for c in CLASSES),
                'med_ms': metric_val(m, 'lat_home_' + k, 'med'), 'p95_ms': metric_val(m, 'lat_home_' + k, 'p(95)'),
                'c503': metric_val(m, f'n_home_{k}_c503', 'count') or 0} for k, _ in HOME_REQUESTS}


def interrupt(p):
    """k6를 멈추고 요약(handleSummary)을 쓰게 한다. Windows는 새 프로세스 묶음에 CTRL_BREAK, 그 밖은 SIGINT."""
    try:
        p.send_signal(signal.CTRL_BREAK_EVENT if IS_WIN else signal.SIGINT)
    except (OSError, ValueError):
        p.terminate()


class Masker:
    def __init__(self, *needles):
        self.needles = [n for n in needles if n]

    def __call__(self, text):
        for n in self.needles:
            text = text.replace(n, '<운영 서버>')
        text = re.sub(r'Bearer [A-Za-z0-9._-]+', 'Bearer ***', text)
        return re.sub(r'eyJ[A-Za-z0-9._-]{10,}', '***', text)


# ---------- 한 구간 ----------

class Run:
    def __init__(self, a):
        self.a = a
        self.seg = SEGMENTS[a.segment]
        self.out = Path(a.out or (HERE.parent / self.seg['out'])).resolve()
        if (self.out / 'meta.json').exists():
            raise RuntimeError(f'{self.out}에 이미 meta.json이 있어 덮어쓰지 않음(다른 --out을 주거나 먼저 옮기세요)')
        self.out.mkdir(parents=True, exist_ok=True)
        self.private = Path(a.private).resolve()
        if REPO in self.private.parents or self.private == REPO:
            raise RuntimeError('--private는 레포 밖 폴더여야 함(토큰 파일)')
        self.ssh = Ssh(a.ssh_key, a.ssh_host)
        host = a.ssh_host.split('@')[-1]
        pub = re.sub(r'^https?://', '', a.public_base).split('/')[0]
        self.mask = Masker(a.public_base, pub, host, host.replace('.', '-'), a.ssh_host)
        self.tunnel = Tunnel(self.ssh)
        self.sampler = Sampler(self.ssh, self.out / 'server-samples.jsonl')
        self.meta = {'started_kst': now_kst(), 'segment': a.segment, 'stages': [], 'stopped': None}
        self.t0_kst = now_kst()
        self.share_cursor = 0
        self.videos = []
        self.k6p = None
        self._waiting = False

    def save(self):
        (self.out / 'meta.json').write_text(json.dumps(self.meta, ensure_ascii=False, indent=1, default=str), encoding='utf-8')

    def pick_videos(self):
        """정답지(국내·선정 Y)에서 릴스·쇼츠를 번갈아 앞에서부터 고른다(12월 15일 1차와 같음). 공유에 reanalyze=true를 붙여 새로 분석하게 한다."""
        with open(REPO / 'eval' / 'extraction' / 'videos.csv', encoding='utf-8') as f:
            rows = list(csv.DictReader(f))
        rows = [r for r in rows if r['selected'] == 'Y' and r['country'] == 'domestic']
        insta = [r for r in rows if r['platform'] == 'instagram_reel']
        yt = [r for r in rows if r['platform'] == 'youtube_shorts']
        picked = []
        for i in range(SHARE_USERS):
            src = insta if i % 2 == 0 else yt
            if src:
                picked.append(src.pop(0))
        self.videos = [{'video_no': r['video_no'], 'platform': r['platform'], 'url': r['url']} for r in picked]
        self.meta['videos'] = self.videos[:self.seg['analyses']]
        if len(self.videos) < self.seg['analyses']:
            raise RuntimeError('정답지 영상이 모자람')

    def rejected_snapshot(self):
        try:
            r = self.ssh.run(REJECTED_CMD, timeout=60)
            return parse_rejected(r.stdout)
        except Exception as e:  # 읽지 못하면 사유를 나누지 못한 것으로 남긴다(측정은 계속)
            log(f'  거절 카운터 읽기 실패: {e}')
            return None

    def watch(self, procs, n_label):
        """단계 중 즉시 중단 조건을 5초마다 본다(Gemini·Google은 15초마다). 걸리면 이유를 돌려준다(k6는 호출자가 끈다)."""
        base_row = self.sampler.latest()
        bad_health = 0
        last_ext = 0
        while any(p.poll() is None for p in procs) or self._waiting:
            time.sleep(5)
            reason = local_stop(self.sampler.latest(), base_row)
            if reason:
                return reason
            if health(self.a.public_base):
                bad_health = 0
            else:
                bad_health += 1
                if bad_health >= 2:
                    return 'health가 UP이 아님(연속 2번)'
            if time.time() - last_ext >= 15:
                last_ext = time.time()
                try:
                    g = gemini_since(self.a.env_file, self.t0_kst)
                    gp = google_since(self.a.env_file, self.t0_kst)
                except Exception as e:  # DB 읽기 실패는 기록만 하고 다음에 다시 본다
                    log(f'  외부 호출 확인 실패: {e}')
                    continue
                self.meta['gemini_live'], self.meta['google_live'] = g, gp
                reason = external_stop(g, gp)
                if reason:
                    return reason
        return None

    def wait_health_recovery(self, cap=300):
        """앱 종료·health 이상으로 멈췄을 때 공개 health가 UP으로 돌아오는지 5초마다 본다(직접 재시작하지 않는다)."""
        t = time.time()
        while time.time() - t < cap:
            if health(self.a.public_base):
                return {'up': True, 'after_s': round(time.time() - t, 1), 'at_kst': now_kst()}
            time.sleep(5)
        return {'up': False, 'after_s': cap, 'at_kst': now_kst()}

    def k6(self, label, base, users, seconds):
        cmd = [find_k6(), 'run', '--quiet', '-e', f'BASE={base}', '-e', f'TOKENS={(self.private / "flow-tokens.json").as_posix()}',
               '-e', f'OUT={self.out.as_posix()}', '-e', f'USERS={users}', '-e', f'DURATION={seconds}s', '-e', 'HEAVY=1',
               '-e', 'SHARE_RATIO=0', '-e', f'ALT_RATIO={ALT_RATIO}', '-e', f'LABEL={label}', (HERE / 'flow.js').as_posix()]
        kw = {'creationflags': subprocess.CREATE_NEW_PROCESS_GROUP} if IS_WIN else {}
        self.k6p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding='utf-8', errors='replace', **kw)
        return self.k6p

    def stop_k6(self):
        p = self.k6p
        if p and p.poll() is None:
            interrupt(p)
            try:
                p.wait(30)
            except subprocess.TimeoutExpired:
                p.kill()

    def post_shares(self, base, k, results):
        def one(i, tok, video):
            body = json.dumps({'url': video['url'], 'reanalyze': True}).encode()
            req = urllib.request.Request(f'{base}/api/shares', data=body, method='POST',
                                         headers={'Authorization': f'Bearer {tok["token"]}', 'Content-Type': 'application/json'})
            t = time.time()
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    status = resp.status
            except urllib.error.HTTPError as e:
                status = e.code
            except Exception:
                status = 0
            results.append({'i': i, 'n': tok['n'], 'video_no': video['video_no'], 'platform': video['platform'],
                            'status': status, 'ms': round((time.time() - t) * 1000)})

        threads = []
        for _ in range(k):
            i = self.share_cursor
            self.share_cursor += 1
            th = threading.Thread(target=one, args=(i, self.share_tokens[i], self.videos[i]))
            th.start()
            threads.append(th)
        for th in threads:
            th.join()

    def segment(self, label, users, seconds, base, shares):
        log(f'구간 {label}: 사용자 {users}명 {seconds}초, 분석 {shares}개, 터널')
        self.sampler.label = label
        rej_before = self.rejected_snapshot()
        t0 = time.time()
        p = self.k6(label, base, users, seconds)
        share_res = []
        share_users = []
        if shares:
            time.sleep(1)
            first = self.share_cursor
            self.post_shares(base, shares, share_res)
            share_users = [self.share_user_ids[self.share_tokens[i]['n']] for i in range(first, self.share_cursor)]
        holder = {}

        def guard():
            reason = self.watch([p], label)
            holder['reason'] = reason
            if reason and p.poll() is None:
                log(f'  즉시 중단: {reason} → k6 끔')
                self.stop_k6()

        wt = threading.Thread(target=guard, daemon=True)
        wt.start()
        try:
            out, _ = p.communicate(timeout=seconds + 120)
        except subprocess.TimeoutExpired:
            p.kill()
            out = (p.communicate()[0] or '') + '\n[t107] k6가 시간 안에 끝나지 않아 멈춤'
        wt.join(timeout=10)
        reason = holder.get('reason')
        t_flow = time.time()
        jobs, capped, waited = [], False, 0
        if shares and not reason:
            self._waiting = True
            wt2 = threading.Thread(target=lambda: holder.update(reason2=self.watch([], label)), daemon=True)
            wt2.start()
            end = time.time() + JOB_WAIT_CAP
            while True:
                jobs = jobs_of(self.a.env_file, share_users)
                done = len(jobs) >= shares and all(j['status'] in ('DONE', 'FAILED') for j in jobs)
                if done or time.time() >= end or holder.get('reason2'):
                    capped = not done
                    break
                time.sleep(10)
            self._waiting = False
            wt2.join(timeout=10)
            reason = holder.get('reason2')
            waited = round(time.time() - t_flow, 1)
        elif shares:
            jobs = jobs_of(self.a.env_file, share_users)
        recovery = None
        if is_app_down(reason):
            log('  앱 종료·health 이상으로 멈춤. health가 UP으로 돌아오는지 최대 300초 본다(직접 재시작하지 않음)')
            recovery = self.wait_health_recovery()
            log(f'  health 회복: {recovery}')
        t1 = time.time()
        rej_after = self.rejected_snapshot()
        (self.out / f'k6-{label}.log').write_text(self.mask(out), encoding='utf-8')
        row = {'label': label, 'users': users, 'public': False, 'analyses': shares, 't0': t0, 't_flow_end': t_flow, 't1': t1,
               't0_kst': datetime.fromtimestamp(t0, KST).strftime('%H:%M:%S'), 't1_kst': datetime.fromtimestamp(t1, KST).strftime('%H:%M:%S'),
               'flow': k6_values(self.out / f'k6-{label}.json'), 'shares': share_res,
               'jobs': [{k: v for k, v in j.items() if k != 'url'} for j in jobs], 'job_wait_s': waited, 'job_wait_capped': capped,
               'server_flow': server_window(self.sampler.window(t0, t_flow)), 'server_all': server_window(self.sampler.window(t0, t1)),
               'rejected_503': diff_rejected(rej_before, rej_after), 'health_recovery': recovery, 'stop_condition': reason}
        row['fails'] = judge(row)
        row['passed'] = not row['fails'] and not reason
        f, s = row['flow'], row['server_all']
        log(f'  {label}: 요청 {f.get("requests")} 성공 {f.get("ok")} 429 {f.get("c429")} 503 {f.get("c503")} 5xx {f.get("c5xx")}'
            f' 응답없음 {f.get("timeout")} p95 {f.get("p95_ms") or 0:.0f}ms | 503 사유 {row["rejected_503"]} | 공유 {[x["status"] for x in share_res]}'
            f' 작업 {[j["status"] for j in jobs]} | CPU {s.get("cpu_busy_pct")}% 남은 메모리 최저 {s.get("mem_avail_min_mib")}MiB'
            f' → {"통과" if row["passed"] else "실패: " + "; ".join(row["fails"] + ([reason] if reason else []))}')
        return row

    def run(self):
        seg = self.seg
        self.meta['options'] = {'segment': self.a.segment, 'stages': seg['stages'], 'analyses': seg['analyses'],
                                'cooldown_s': seg['cooldown'], 'stage_seconds': STAGE_SECONDS, 'alt_ratio': ALT_RATIO,
                                'google_cap': GOOGLE_MAX_CALLS, 'gemini_cap': GEMINI_MAX_ATTEMPTS, 'platform': sys.platform}
        if self.a.segment == 'B':
            self.meta['gate_b'] = check_gate_b(self.a)  # main에서 이미 통과했다. 기록만 남긴다
        pre = precheck_values(self.a.env_file)
        self.meta['precheck_at_start'] = pre
        for w in precheck_warnings(pre):
            log(w)
        fails = precheck_verdict(pre, seeded=True)
        if fails:  # 결과 폴더에 meta.json을 남기지 않는다(고친 뒤 같은 --out으로 다시 돌릴 수 있게)
            raise RuntimeError('시작 조건 아님: ' + '; '.join(fails))
        pool = query(self.a.env_file, f"""select count(distinct tp.google_place_id),
            count(distinct tp.google_place_id) filter (where s.checked_at <= (now() at time zone 'Asia/Seoul') - interval '30 days')
            from trip_places tp join itineraries i on i.id = tp.itinerary_id join trips t on t.id = i.trip_id
            join users u on u.id = t.user_id
            left join places p on p.google_place_id = tp.google_place_id left join place_photo_searches s on s.place_id = p.id
            where u.provider = '{prod_db.PROVIDER}'""")
        self.meta['trip_place_pool'] = {'places': int(pool[0][0]), 'photo_older_30d': int(pool[0][1])}
        self.save()
        if seg['analyses']:
            self.pick_videos()  # 토큰을 만들기 전에 고른다
        try:
            _, self.share_tokens, users = mint_tokens(self.ssh, self.a.env_file, self.private)
        except BaseException:
            self.drop_tokens()
            raise
        self.share_user_ids = users
        tunnel_base = f'http://127.0.0.1:{TUNNEL_PORT}'
        try:
            self.sampler.start()
            time.sleep(6)
            self.tunnel.open()
            self.meta['idle_before'] = server_window(self.sampler.rows[-3:])
            for i, n in enumerate(seg['stages']):
                row = self.segment(f'{seg["label"]}-u{n}', n, STAGE_SECONDS, tunnel_base, seg['analyses'])
                self.meta['stages'].append(row)
                self.save()
                if not row['passed']:
                    self.meta['stopped'] = f'{n}명에서 멈춤: ' + '; '.join(row['fails'] + ([row['stop_condition']] if row['stop_condition'] else []))
                    break
                if i + 1 < len(seg['stages']):
                    self.sampler.label = f'cooldown-u{n}'
                    time.sleep(seg['cooldown'])
            passed = [r['users'] for r in self.meta['stages'] if r['passed']]
            self.meta['max_users_passed'] = max(passed) if passed else 0
        finally:
            self.stop_k6()  # Ctrl-C로 멈춰도 k6(다른 프로세스 묶음)가 남지 않게
            self.tunnel.close()
            self.meta['tunnel_closed_kst'] = now_kst()
            time.sleep(10)
            self.sampler.label = 'after'
            time.sleep(20)
            self.sampler.stop()
            self.drop_tokens()
            try:
                self.finish()
            finally:
                self.save()

    def drop_tokens(self):
        try:
            (self.private / 'flow-tokens.json').unlink()
        except FileNotFoundError:
            pass

    def finish(self):
        self.meta['ended_kst'] = now_kst()
        try:
            self.meta['gemini_total'] = gemini_since(self.a.env_file, self.t0_kst)
            self.meta['google_total'] = google_since(self.a.env_file, self.t0_kst)
            self.meta['external_calls'] = calls_by_provider(self.a.env_file, self.t0_kst, '2999-01-01')
        except Exception as e:
            self.meta['gemini_total_error'] = str(e)
        start = int(min([r['t0'] for r in self.meta['stages']] or [time.time() - 60])) - 60
        end = int(time.time())
        gc = self.ssh.run('sudo tail -n 30000 /opt/trova-backend/gc-logs/gc.log', timeout=120).stdout
        with gzip.open(self.out / 'gc.log.gz', 'wt', encoding='utf-8') as f:
            f.write(self.mask(gc))
        patterns = {'error': ' ERROR ', 'warn': ' WARN ', 'server_busy': 'SERVER_BUSY', 'heavy_reject': 'HeavyWork',
                    'gemini_429': 'RESOURCE_EXHAUSTED', 'http_429': ' 429', 'oom': 'OutOfMemory'}
        counts = {}
        for k, pat in patterns.items():
            r = self.ssh.run(f"journalctl -u trova-backend --since @{start} --until @{end} --no-pager -o cat | grep -c -- '{pat}' || true", timeout=120)
            counts[k] = int((r.stdout.strip() or '0').splitlines()[-1])
        self.meta['app_log_counts'] = {'since_epoch': start, 'until_epoch': end, **counts}
        # -o cat: journald 머리(시각·호스트 이름)를 빼고 앱 줄만 남긴다
        errs = self.ssh.run(f"journalctl -u trova-backend --since @{start} --until @{end} --no-pager -o cat | grep -E ' (ERROR|WARN) ' | tail -n 300 || true", timeout=120).stdout
        (self.out / 'app-log-warn-error-masked.txt').write_text(self.mask(errs), encoding='utf-8')


def check_gate_b(a):
    base_min, per = samples_mem_min(Path(a.baseline or BASELINE) / 'server-samples.jsonl')
    fails = gate_b(load_meta(Path(a.a_out) if a.a_out else HERE.parent / 'raw-a'), base_min)
    return {'baseline_mem_min_mib': base_min, 'baseline_per_stage': per, 'fails': fails}


def load_meta(folder):
    p = Path(folder) / 'meta.json'
    return json.loads(p.read_text(encoding='utf-8')) if p.exists() else None


# ---------- 보고서 ----------

def fmt_s(ms):
    return f'{ms / 1000:.2f}' if ms is not None else '-'


def fmt_pct(x):
    return f'{x:.2%}' if x is not None else '-'


def home_table(out, rows, baseline_dir, baseline_rows):
    """요청별 값은 k6 원본 json에서 읽는다(meta에는 중앙값이 없음). 12월 15일 원본에 요청별 지표가 없으면 그렇게 적는다."""
    lines = ['## 홈 화면 요청 8개(요청별 중앙값 / p95, 초)', '']
    cur = [(f'{r["users"]}명', k6_metrics(Path(out) / f'k6-{r["label"]}.json')) for r in rows]
    base = [(f'12월 15일 {r["users"]}명', k6_metrics(Path(baseline_dir) / f'k6-{r["label"]}.json')) for r in baseline_rows] if baseline_dir else []
    have = [(n, home_values(m)) for n, m in cur + base if home_values(m)]
    if have:
        lines.append('| 요청 | ' + ' | '.join(n for n, _ in have) + ' |')
        lines.append('|---|' + '---|' * len(have))
        for k, name in HOME_REQUESTS:
            cells = [f'{fmt_s(hv[k]["med_ms"])} / {fmt_s(hv[k]["p95_ms"])} ({hv[k]["count"]}건)' for _, hv in have]
            lines.append(f'| `{name}` | ' + ' | '.join(cells) + ' |')
    else:
        lines.append('- 요청별 값이 있는 단계가 없음.')
    if base and not any(home_values(m) for _, m in base):
        lines += ['', '- 12월 15일 원본에 요청별 값 없음(k6 요약에 홈 8개를 묶은 `lat_home`만 있다). 그래서 요청별 비교 칸은 없고 아래 묶음 값만 나란히 둔다.']
    if cur and not any(home_values(m) for _, m in cur):
        lines += ['', f'- 이 폴더({Path(out).name}) 원본에 요청별 값 없음.']
    both = cur + base
    lines += ['', '홈 8개를 묶은 값(`lat_home`, 중앙값 / p95, 초):', '',
              '| | ' + ' | '.join(n for n, _ in both) + ' |', '|---|' + '---|' * len(both),
              '| 홈 묶음 | ' + ' | '.join(f'{fmt_s(metric_val(m or {}, "lat_home", "med"))} / {fmt_s(metric_val(m or {}, "lat_home", "p(95)"))}'
                                     for _, m in both) + ' |']
    return lines


def overall_table(rows, baseline_rows):
    base_by_users = {r['users']: r for r in baseline_rows}
    lines = ['## 단계별 전체(흐름 요청, SSE 제외)', '',
             '| 단계 | 판정 | 요청 | p50 초 | p95 초 | p99 초 | 오류율 | 5xx | 응답 없음(시간 초과/연결 등) | 503 | 429 | 4xx | 남은 메모리 최저 MiB | 12월 15일 2차 p95 초 | 12월 15일 2차 오류율 |',
             '|' + '---|' * 15]
    for r in rows:
        f, s = r['flow'], r['server_all']
        b = base_by_users.get(r['users']) if r['users'] in (50, 100) else None
        t0, t1 = f.get('status0_timeout'), f.get('status0_other')
        tmo = f'{f.get("timeout")}' + (f' ({t0}/{t1})' if t0 is not None or t1 is not None else '')
        lines.append(f'| {r["label"]} | {"통과" if r["passed"] else "실패"} | {f.get("requests")} | {fmt_s(f.get("p50_ms"))} | {fmt_s(f.get("p95_ms"))} |'
                     f' {fmt_s(f.get("p99_ms"))} | {fmt_pct(error_rate(f))} | {(f.get("c5xx") or 0) + (f.get("sse_bad") or {}).get("c5xx", 0)} | {tmo} |'
                     f' {f.get("c503")} | {f.get("c429")} | {f.get("c4xx")} | {s.get("mem_avail_min_mib")} |'
                     f' {fmt_s(b["flow"].get("p95_ms")) if b else "-"} | {fmt_pct(error_rate(b["flow"])) if b else "-"} |')
    if baseline_rows:
        lines += ['', '12월 15일 2차 전체: ' + ', '.join(f'{r["users"]}명 p95 {fmt_s(r["flow"].get("p95_ms"))}초 오류율 {fmt_pct(error_rate(r["flow"]))}'
                                                  for r in baseline_rows) + '. 비교는 50명·100명만 한다(75명은 이번에 돌리지 않음).']
    return lines


def rejected_table(rows):
    lines = ['## 503 거절 사유별', '',
             '사유는 응답 본문에 없다(본문 code는 언제나 `SERVER_BUSY`). 서버 지표 카운터를 구간 앞뒤로 읽은 차이다. 카운터는 실제 사용자 거절도 함께 센다.', '',
             '| 단계 | k6가 받은 503 | 503 난 요청 종류 | ' + ' | '.join(n for _, n in REASON_NAMES) + ' | 무거운 경로(lane/reason) | 서버 합계 | 비고 |',
             '|' + '---|' * (6 + len(REASON_NAMES))]
    for r in rows:
        f = r['flow']
        steps = ', '.join(f'{k} {v["c503"]}' for k, v in (f.get('by_step') or {}).items() if v.get('c503')) or '-'
        rc = reason_columns(r.get('rejected_503'))
        if rc is None:
            note = '이 측정은 사유 카운터를 기록하지 않음' if 'rejected_503' not in r else '서버 카운터를 읽지 못함'
            lines.append(f'| {r["label"]} | {f.get("c503")} | {steps} | ' + ' | '.join('-' for _ in REASON_NAMES) + f' | - | - | {note} |')
            continue
        heavy = ', '.join(f'{k} {v}' for k, v in rc['heavy'].items()) or '0'
        note = '앱 재시작으로 카운터가 0부터 다시 셈' if rc['reset'] else ''
        lines.append(f'| {r["label"]} | {f.get("c503")} | {steps} | ' + ' | '.join(str(x) for x in rc['admission']) +
                     f' | {heavy} | {rc["total"]} | {note} |')
    return lines


def report(out, baseline_dir=None, write=True):
    out = Path(out)
    meta = load_meta(out)
    if meta is None:
        raise RuntimeError(f'{out}/meta.json 없음')
    rows = list(meta.get('stages', []))
    baseline_dir = Path(baseline_dir).resolve() if baseline_dir else (BASELINE if BASELINE.exists() else None)
    bmeta = load_meta(baseline_dir) if baseline_dir else None
    brows = list((bmeta or {}).get('stages', []))
    # 12월 15일 폴더 자체를 확인할 때는 자기 자신과 나란히 놓지 않는다(메모리 최저는 그대로 계산)
    hrows = [] if baseline_dir and baseline_dir == out.resolve() else brows
    lines = [f'# T107 결과 요약(자동 생성): {out.name}', '', f'- 구간 {meta.get("segment", "-")}, 시작 {meta.get("started_kst")} / 끝 {meta.get("ended_kst")} (KST)',
             f'- 버틴 최대 사용자: {meta.get("max_users_passed")}명', f'- 멈춘 이유: {meta.get("stopped") or "없음(마지막 단계까지 통과)"}',
             f'- Gemini(시작 뒤): {meta.get("gemini_total")}', f'- Google 장소(시작 뒤): {meta.get("google_total")}',
             f'- 시작 때 확인값: {meta.get("precheck_at_start")}', f'- 실행 옵션: {meta.get("options")}', f'- 여행 장소: {meta.get("trip_place_pool")}', '']
    lines += overall_table(rows, brows) + ['']
    lines += home_table(out, rows, baseline_dir if hrows else None, hrows) + ['']
    lines += rejected_table(rows) + ['']
    # B 판단용 남은 메모리
    base_min, per = samples_mem_min(baseline_dir / 'server-samples.jsonl') if baseline_dir else (None, {})
    lines += ['## 구간 B(200명) 판단용 남은 메모리', '',
              f'- 12월 15일 2차 최저(원본 샘플 직접 계산, 단계 동안): {base_min}MiB, 단계별 {per}']
    st100 = next((r for r in rows if r['users'] == 100), None)
    if st100:
        fails = gate_b(meta, base_min)
        lines.append(f'- 이번 100명 단계 남은 메모리 최저: {st100["server_all"].get("mem_avail_min_mib")}MiB, 오류 {error_count(st100["flow"])}건')
        lines.append('- 판단: ' + ('200명을 돌려도 됨(조건 충족)' if not fails else '200명은 돌리지 않음: ' + '; '.join(fails)))
    lines += ['', '## 실패·중단 사유', '']
    for r in rows:
        if not r['passed']:
            lines.append(f'- {r["label"]}: ' + '; '.join(r['fails'] + ([r['stop_condition']] if r['stop_condition'] else [])))
        if r.get('health_recovery'):
            lines.append(f'- {r["label"]} health 회복: {r["health_recovery"]}')
    lines += ['', '## 단계별 요청 종류(p95 초 / 수 / 503 / 429 / 응답 없음)', '']
    for r in rows:
        bs = r['flow'].get('by_step', {})
        parts = [f'{k} {fmt_s(v["p95_ms"])}/{v["count"]}/{v["c503"]}/{v["c429"]}/{v["timeout"]}' for k, v in bs.items() if v['count']]
        lines.append(f'- {r["label"]}: ' + ', '.join(parts))
    lines += ['', '## 서버 지표(구간 전체)', '', '| 단계 | 서버 CPU % | steal % | java 코어 | sshd 코어 | java RSS 최대 MiB | swap 최대 MiB | 분석 파이썬 최대 | 분석 결과 |',
              '|' + '---|' * 9]
    for r in rows:
        s = r['server_all']
        jobs = ', '.join(f'{j["status"]} {j["secs"]:.0f}초' for j in r['jobs']) or '-'
        lines.append(f'| {r["label"]} | {s.get("cpu_busy_pct")} | {s.get("cpu_steal_pct")} | {s.get("java_cores")} | {s.get("sshd_cores")} |'
                     f' {s.get("java_rss_max_mib")} | {s.get("swap_used_max_mib")} | {s.get("python_max")} | {jobs} |')
    lines += ['', '## 외부 호출(api_call_logs, 시작 뒤)', '', '| provider | operation | 호출 | 시도 | 실패 |', '|---|---|---|---|---|']
    for c in meta.get('external_calls', []):
        lines.append(f'| {c["provider"]} | {c["operation"]} | {c["calls"]} | {c["attempts"]} | {c["failed"]} |')
    lines += ['', f'앱 로그 건수: {meta.get("app_log_counts")}', '']
    text = '\n'.join(lines)
    if write:
        (out / 'summary.md').write_text(text, encoding='utf-8', newline='\n')
    print(text)
    return text


# ---------- 운영에 닿지 않는 k6 확인 ----------

def selftest_k6(folder):
    """닫힌 로컬 포트(127.0.0.1:9)로 1명 5초. k6가 이 노트북에서 돌고 요약 json에 이 도구가 읽는 지표가 있는지만 본다."""
    folder = Path(folder).resolve()
    if REPO in folder.parents:
        raise RuntimeError('--out은 레포 밖 임시 폴더로')
    folder.mkdir(parents=True, exist_ok=True)
    tokens = folder / 'fake-tokens.json'
    tokens.write_text(json.dumps([{'n': 1, 'token': 'fake', 'tripId': 1}]), encoding='utf-8')
    cmd = [find_k6(), 'run', '--quiet', '-e', 'BASE=http://127.0.0.1:9', '-e', f'TOKENS={tokens.as_posix()}', '-e', f'OUT={folder.as_posix()}',
           '-e', 'USERS=1', '-e', 'DURATION=5s', '-e', 'RAMP_S=0', '-e', 'HEAVY=1', '-e', 'SHARE_RATIO=0', '-e', 'ALT_RATIO=0',
           '-e', 'LABEL=selftest', (HERE / 'flow.js').as_posix()]
    r = subprocess.run(cmd, capture_output=True, encoding='utf-8', errors='replace', timeout=120)
    print((r.stdout or '')[-800:])
    v = k6_values(folder / 'k6-selftest.json')
    problems = []
    if v.get('missing'):
        problems.append('k6-selftest.json이 없음(handleSummary가 안 돌았음)')
    else:
        if not v['requests']:
            problems.append('요청 수 0(n_* 지표를 못 읽음)')
        if v['timeout'] != v['requests']:
            problems.append(f'닫힌 포트인데 응답 없음 {v["timeout"]}/{v["requests"]}')
        if not v['home_by_req']:
            problems.append('홈 요청별 지표(lat_home_*)를 못 읽음')
        if v['status0_other'] is None:
            problems.append('n_status0_other 지표를 못 읽음')
    print('k6 확인:', '문제 없음' if not problems else '; '.join(problems), '| 요청', v.get('requests'), '| 상태0 기타', v.get('status0_other'))
    tokens.unlink()
    return 0 if not problems else 1


def main():
    if hasattr(sys.stdout, 'reconfigure'):
        sys.stdout.reconfigure(encoding='utf-8', errors='replace')  # PowerShell로 넘겨도 한글이 깨지지 않게
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['precheck', 'seed', 'run', 'gate-b', 'report', 'cleanup', 'verify-cleanup', 'selftest-k6'])
    ap.add_argument('--segment', choices=sorted(SEGMENTS))
    ap.add_argument('--env-file')
    ap.add_argument('--ssh-key')
    ap.add_argument('--ssh-host')
    ap.add_argument('--public-base')
    ap.add_argument('--out')
    ap.add_argument('--private')
    ap.add_argument('--a-out', help='gate-b·run B: 구간 A 결과 폴더(기본 ../raw-a)')
    ap.add_argument('--baseline', help='12월 15일 2차 raw-web 폴더(기본 ../../2026-12-15-prod-capacity/raw-web)')
    ap.add_argument('--no-write', action='store_true', help='report: summary.md를 쓰지 않고 화면에만 낸다(12월 15일 폴더 확인용)')
    a = ap.parse_args()
    if a.cmd == 'precheck':
        pre = precheck_values(a.env_file)
        for k, v in pre.items():
            print(f'{k} | {v}')
        for w in precheck_warnings(pre):
            print(w)
        fails = precheck_verdict(pre, seeded=False)
        print('시작해도 됨' if not fails else '시작하지 않음: ' + '; '.join(fails))
        return 0 if not fails else 1
    if a.cmd == 'verify-cleanup':
        rows = query(a.env_file, (HERE / 'sql' / 'verify_cleanup.sql').read_text(encoding='utf-8'))
        for r in rows:
            print(' | '.join(r))
        # loadtest_users는 다른 시험 계정(2026-12-09 loadtest 50명)까지 세므로 보여 주기만 하고 판정에서 뺀다.
        left = {r[0]: r[1] for r in rows if r[0] not in VERIFY_CLEANUP_SHOW_ONLY}
        ok = all(v == '0' for v in left.values())
        print('지워짐(모두 0)' if ok else '남은 행 있음')
        return 0 if ok else 1
    if a.cmd in ('seed', 'cleanup'):
        body = "set statement_timeout = '60s';\n" + (prod_db.seed_sql() if a.cmd == 'seed' else prod_db.CLEANUP)
        return prod_db.run(a.env_file, body)
    if a.cmd == 'gate-b' or (a.cmd == 'run' and a.segment == 'B'):
        g = check_gate_b(a)
        print(f'12월 15일 2차 남은 메모리 최저 {g["baseline_mem_min_mib"]}MiB (단계별 {g["baseline_per_stage"]})')
        print('구간 B를 돌려도 됨' if not g['fails'] else '구간 B를 돌리지 않음: ' + '; '.join(g['fails']))
        if g['fails'] or a.cmd == 'gate-b':
            return 0 if not g['fails'] else 1
    if a.cmd == 'report':
        report(Path(a.out).resolve(), a.baseline, write=not a.no_write)
        return 0
    if a.cmd == 'selftest-k6':
        return selftest_k6(a.out)
    if not a.segment or not all([a.env_file, a.ssh_key, a.ssh_host, a.public_base, a.private]):
        ap.error('run에는 --segment, --env-file, --ssh-key, --ssh-host, --public-base, --private가 필요')
    run = Run(a)

    def on_signal(*_):
        raise KeyboardInterrupt

    if not IS_WIN:  # Windows는 Ctrl-C가 KeyboardInterrupt로 온다
        signal.signal(signal.SIGTERM, on_signal)
    run.run()
    report(run.out, a.baseline)
    return 0


if __name__ == '__main__':
    sys.exit(main())

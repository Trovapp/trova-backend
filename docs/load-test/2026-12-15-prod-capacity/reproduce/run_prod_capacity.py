#!/usr/bin/env python3
"""T91 운영 부하 시험: 지금 운영이 동시 사용자 몇 명까지 버티나. 표준 라이브러리만 쓴다.

usage:
  python3 run_prod_capacity.py precheck --env-file <운영 DB 환경 파일>
  python3 run_prod_capacity.py seed     --env-file <운영 DB 환경 파일>
  python3 run_prod_capacity.py run      --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@host>
                                        --public-base <https://운영 주소> --out <결과 폴더> --private <레포 밖 임시 폴더>
                                        [--parts check,compare,stages] [--stages 10,20,30] [--cooldown 20] [--no-analysis]
                                        [--alt-ratio 0] [--google-cap 80]
  2차(웹 요청만): run ... --out <raw-web 폴더> --parts stages --stages 50,75,100 --cooldown 30 --no-analysis
  3차(대안 찾기 포함, 장소는 2차와 같은 4곳): seed ...
                                 run ... --out <raw-alt 폴더> --parts stages --stages 50,75,100 --cooldown 30 --no-analysis
                                         --alt-ratio 0.15 --google-cap 400
  장소를 넓히려면 seed에 --place-pool-days, --place-pool-max를 준다. 3차 때는 조건을 갖춘 장소가 4곳뿐이라 쓰지 않았다.
  python3 run_prod_capacity.py report   --out <결과 폴더>
  python3 run_prod_capacity.py cleanup  --env-file <운영 DB 환경 파일>

run 순서(README "시나리오", 측정 전에 고정):
  1. check    터널로 1명 120초(공유 없음). 하네스·토큰·터널이 도는지만 본다(판정은 하되 결과 표와 따로).
  2. compare  10명 180초를 공개 주소(Caddy 거침, IP 한도 안)와 터널로 한 번씩(공유 없음). 터널 영향(응답 시간·서버 CPU·sshd 몫)을 본다.
  3. stages   터널로 10 → 20 → 30 → 50 → 75 → 100명, 단계마다 흐름 180초 + 영상 분석 min(N // 10, 3)개를 1초 뒤 동시에.
              흐름이 끝나면 그 단계 분석이 끝날 때까지 최대 300초 기다리고 판정한다. 단계 사이 쉼 20초.
버틴다 기준(단계마다): 앱 종료·재시작 0, 5xx(503 제외) 0, 응답 없음(시간 초과) 1% 미만(SSE 제외), 분석 실패 0(FAILED 또는 대기 상한 초과).
즉시 중단(단계 중에도 5초마다 확인, 걸리면 k6를 끄고 다음 단계로 가지 않는다):
  health가 UP이 아님(연속 2번), MemAvailable < 80MiB, SwapFree가 단계 시작보다 200MiB 넘게 줄어듦,
  java PID·재시작 수 변화, Gemini 429·RESOURCE_EXHAUSTED 1건, 시작 뒤 Gemini 시도 합계(재시도 포함) 150 이상,
  시작 뒤 google-places 호출 80 이상(GCP 예산 1달러 보호, --google-cap으로 바꿈),
  공개 주소 단계에서 429가 요청의 절반 이상.
- 토큰은 서버 안에서 JWT_SECRET으로 만들고(서버 밖으로 비밀 값이 나오지 않음) --private 폴더에 600으로 둔 뒤 끝나면 지운다.
- 결과 파일에는 서버 주소·사용자 이름을 남기지 않는다(<운영 서버>로 바꿈).
"""
import argparse
import base64
import csv
import gzip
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
from datetime import datetime
from zoneinfo import ZoneInfo

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
sys.path.insert(0, str(HERE))
import prod_db  # noqa: E402

KST = ZoneInfo('Asia/Seoul')
STAGES = [10, 20, 30, 50, 75, 100]
STAGE_SECONDS = 180
CHECK_SECONDS = 120
COOLDOWN = 20
JOB_WAIT_CAP = 300
MAX_SHARES = 3
TIMEOUT_LIMIT = 0.01
MEM_AVAIL_MIN_KIB = 80 * 1024
SWAP_DROP_MAX_KIB = 200 * 1024
GEMINI_MAX_ATTEMPTS = 150
# GCP는 예산 1달러를 넘으면 결제가 끊겨 운영 장소 검색이 멈춘다(매니저 지시 2026-12-15). 대안 찾기는 캐시 없이 Google 근처 검색을 부른다.
# 3차는 --google-cap 400으로 올렸다. 이번 달 근처 검색 459건에 더해도 Enterprise 무료 월 1,000건 안이다(README "3차").
GOOGLE_MAX_CALLS = 80
# 대안 찾기 비율 기본값. 측정 전에 0으로 바꿨다(2026-12-15 02:06 KST, 매니저 지시: Google 상한을 올리지 않고 대안 찾기를 뺀다).
# 3차는 --alt-ratio 0.15(T88 원래 비율)로 넘긴다.
ALT_RATIO = 0
TUNNEL_PORT = 18080
FLOW_USERS = prod_db.FLOW_USERS
SHARE_USERS = prod_db.SHARE_USERS
CLASSES = ['ok', 'c4xx', 'c429', 'c503', 'c5xx', 'timeout']
STEPS = ['home', 'trip', 'place_detail', 'photo', 'memo', 'order', 'gap', 'alternatives', 'share', 'pending']
CG = '/sys/fs/cgroup/system.slice/trova-backend.service'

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

# 서버에서 2초마다 한 줄. 필드: 시각 | /proc/stat cpu 줄 | MemAvailable SwapTotal SwapFree(KiB) | 서비스 cgroup 메모리(B) CPU(µs)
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


def now_kst():
    return datetime.now(KST).strftime('%Y-%m-%d %H:%M:%S')


def log(msg):
    print(f'[{datetime.now(KST).strftime("%H:%M:%S")}] {msg}', flush=True)


# ---------- 운영 DB ----------

def query(env_file, sql):
    """읽기 전용 트랜잭션으로 SQL을 실행하고 줄마다 '|'로 나눈 값을 돌려준다."""
    reason = prod_db.check_sql(sql)
    if reason:
        raise RuntimeError(reason)
    env = {**os.environ, **prod_db.pg_env(env_file)}
    env.pop('PGOPTIONS', None)
    r = subprocess.run([prod_db.find_psql(), '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-A', '-t', '-F', '|'],
                       input=prod_db.wrap(sql), text=True, env=env, capture_output=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError('운영 DB 읽기 실패: ' + r.stderr.strip()[:300])
    return [line.split('|') for line in r.stdout.splitlines() if line.strip()]


def gemini_since(env_file, t0):
    rows = query(env_file, f"""select count(*), coalesce(sum(coalesce(attempts,1)),0),
        count(*) filter (where error_message ilike '%429%' or error_message ilike '%RESOURCE_EXHAUSTED%'),
        count(*) filter (where coalesce(attempts,1) > 1), count(*) filter (where not success)
        from api_call_logs where provider = 'gemini' and created_at >= '{t0}'""")
    c = rows[0]
    return {'calls': int(c[0]), 'attempts': int(c[1]), 'c429': int(c[2]), 'retried': int(c[3]), 'failed': int(c[4])}


def google_since(env_file, t0):
    """시작 뒤 google-places 호출(대안 근처 검색·장소 상세 등 모든 operation). 시도는 attempts 합(없으면 1)."""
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


def recent_urls(env_file):
    rows = query(env_file, """select source_url from processing_jobs
        where created_at > (now() at time zone 'Asia/Seoul') - interval '8 days'""")
    return {r[0] for r in rows}


# ---------- 서버(ssh) ----------

class Ssh:
    def __init__(self, key, host):
        self.key, self.host = os.path.expanduser(key), host

    def base(self):
        return ['ssh', '-i', self.key, '-o', 'ConnectTimeout=15', '-o', 'ServerAliveInterval=10', '-o', 'BatchMode=yes']

    def run(self, cmd, **kw):
        return subprocess.run(self.base() + [self.host, cmd], capture_output=True, text=True, **kw)

    def popen(self, cmd, **kw):
        return subprocess.Popen(self.base() + [self.host, cmd], **kw)


def mint_tokens(ssh, env_file, private):
    r = subprocess.run([prod_db.find_psql(), '-X', '-q', '-A', '-t'], input=prod_db.wrap(prod_db.IDS), text=True,
                       capture_output=True, env={**os.environ, **prod_db.pg_env(env_file)}, timeout=60)
    ids = json.loads(r.stdout.strip() or '[]')
    if len(ids) != FLOW_USERS + SHARE_USERS or any(i['n'] <= FLOW_USERS and not i['tripId'] for i in ids):
        raise RuntimeError(f'테스트 계정이 {len(ids)}명이라 시작하지 않음(seed 먼저)')
    script = base64.b64encode(MINT.encode()).decode()
    minted = ssh.run(f'sudo python3 -c "$(echo {script} | base64 -d)"', input=json.dumps(ids), timeout=60)
    rows = json.loads(minted.stdout)
    private.mkdir(parents=True, exist_ok=True)
    os.chmod(private, 0o700)
    flow = private / 'flow-tokens.json'
    flow.write_text(json.dumps([x for x in rows if x['n'] <= FLOW_USERS]))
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
                                  stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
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
        self.p = self.ssh.popen('bash -s', stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        self.p.stdin.write(SAMPLER)
        self.p.stdin.close()
        with open(self.path, 'a', encoding='utf-8') as f:
            for line in self.p.stdout:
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

def k6_values(path):
    if not path.exists():
        return {'missing': True}
    m = json.loads(path.read_text()).get('metrics', {})

    def val(name, field):
        return m.get(name, {}).get('values', {}).get(field)

    row = {'requests': sum(val('n_' + c, 'count') or 0 for c in CLASSES), 'p50_ms': val('lat_all', 'med'),
           'p95_ms': val('lat_all', 'p(95)'), 'p99_ms': val('lat_all', 'p(99)'), 'max_ms': val('lat_all', 'max'),
           'retry_after': val('n_retry_after', 'count') or 0, 'sessions': val('n_sessions', 'count') or 0,
           'sse_held': val('n_sse_held', 'count') or 0, 'sse_bad': {c: val('n_sse_' + c, 'count') or 0 for c in CLASSES}}
    for c in CLASSES:
        row[c] = val('n_' + c, 'count') or 0
    row['by_step'] = {s: {'p95_ms': val('lat_' + s, 'p(95)'), 'count': sum(val(f'n_{s}_{c}', 'count') or 0 for c in CLASSES),
                          **{c: val(f'n_{s}_{c}', 'count') or 0 for c in CLASSES}} for s in STEPS}
    return row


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
        self.out = Path(a.out).resolve()
        self.out.mkdir(parents=True, exist_ok=True)
        self.private = Path(a.private).resolve()
        self.ssh = Ssh(a.ssh_key, a.ssh_host)
        host = a.ssh_host.split('@')[-1]
        pub = re.sub(r'^https?://', '', a.public_base).split('/')[0]
        self.mask = Masker(a.public_base, pub, host, host.replace('.', '-'), a.ssh_host)
        self.tunnel = Tunnel(self.ssh)
        self.sampler = Sampler(self.ssh, self.out / 'server-samples.jsonl')
        self.meta = {'started_kst': now_kst(), 'stages': [], 'stopped': None}
        self.t0_kst = now_kst()
        self.share_cursor = 0
        self.stop_reason = None
        self.videos = []
        self._waiting = False

    def save(self):
        (self.out / 'meta.json').write_text(json.dumps(self.meta, ensure_ascii=False, indent=1, default=str), encoding='utf-8')

    def pick_videos(self):
        """정답지(국내·선정 Y)에서 릴스·쇼츠를 번갈아 앞에서부터 고른다. 정답지 100개는 12-14 T89에서 모두 분석돼
        재사용 결과(ADR 0067)가 남아 있으므로, 공유에 reanalyze=true를 붙여 새로 분석하게 한다(T89 측정과 같은 방식)."""
        rows = list(csv.DictReader(open(REPO / 'eval' / 'extraction' / 'videos.csv', encoding='utf-8')))
        rows = [r for r in rows if r['selected'] == 'Y' and r['country'] == 'domestic']
        insta = [r for r in rows if r['platform'] == 'instagram_reel']
        yt = [r for r in rows if r['platform'] == 'youtube_shorts']
        picked = []
        for i in range(SHARE_USERS):
            src = insta if i % 2 == 0 else yt
            if src:
                picked.append(src.pop(0))
        self.videos = [{'video_no': r['video_no'], 'platform': r['platform'], 'url': r['url']} for r in picked]
        self.meta['videos'] = self.videos
        if len(self.videos) < SHARE_USERS:
            raise RuntimeError('정답지 영상이 모자람')

    def watch(self, procs, public, n_label):
        """단계 중 즉시 중단 조건을 5초마다 본다. 걸리면 이유를 돌려준다(k6는 호출자가 끈다)."""
        base_row = self.sampler.latest()
        bad_health = 0
        last_gemini = 0
        while any(p.poll() is None for p in procs) or getattr(self, '_waiting', False):
            time.sleep(5)
            r = self.sampler.latest()
            if r and base_row:
                if r['availKiB'] < MEM_AVAIL_MIN_KIB:
                    return f'남은 메모리 {r["availKiB"] // 1024}MiB < 80MiB'
                if base_row['swapFreeKiB'] - r['swapFreeKiB'] > SWAP_DROP_MAX_KIB:
                    return f'swap 사용이 단계 시작보다 {(base_row["swapFreeKiB"] - r["swapFreeKiB"]) // 1024}MiB 늘어남'
                if r['pid'] != base_row['pid'] or r['restarts'] != base_row['restarts'] or r['active'] != 'active':
                    return f'앱 종료·재시작(pid {base_row["pid"]}→{r["pid"]}, 재시작 {base_row["restarts"]}→{r["restarts"]}, {r["active"]})'
            if health(self.a.public_base):
                bad_health = 0
            else:
                bad_health += 1
                if bad_health >= 2:
                    return 'health가 UP이 아님(연속 2번)'
            if time.time() - last_gemini >= 15:
                last_gemini = time.time()
                try:
                    g = gemini_since(self.a.env_file, self.t0_kst)
                except Exception as e:  # DB 읽기 실패는 기록만 하고 다음에 다시 본다
                    log(f'  Gemini 확인 실패: {e}')
                    continue
                self.meta['gemini_live'] = g
                if g['c429']:
                    return f'Gemini 429·RESOURCE_EXHAUSTED {g["c429"]}건'
                if g['attempts'] >= GEMINI_MAX_ATTEMPTS:
                    return f'Gemini 시도 합계 {g["attempts"]} ≥ {GEMINI_MAX_ATTEMPTS}'
                try:
                    gp = google_since(self.a.env_file, self.t0_kst)
                except Exception as e:
                    log(f'  Google 확인 실패: {e}')
                    continue
                self.meta['google_live'] = gp
                if max(gp['calls'], gp['attempts']) >= self.a.google_cap:
                    return f'Google 장소 호출 {max(gp["calls"], gp["attempts"])} ≥ {self.a.google_cap}(Google 상한)'
            if public:
                partial = self.out / f'k6-{n_label}.json'
                if partial.exists():
                    v = k6_values(partial)
                    if v['requests'] and v['c429'] / v['requests'] >= 0.5:
                        return f'공개 주소 429가 요청의 {v["c429"] / v["requests"]:.0%}'
        return None

    def k6(self, label, base, users, seconds):
        cmd = ['k6', 'run', '--quiet', '-e', f'BASE={base}', '-e', f'TOKENS={self.private / "flow-tokens.json"}',
               '-e', f'OUT={self.out}', '-e', f'USERS={users}', '-e', f'DURATION={seconds}s', '-e', 'HEAVY=1',
               '-e', 'SHARE_RATIO=0', '-e', f'ALT_RATIO={self.a.alt_ratio}', '-e', f'LABEL={label}', str(HERE / 'flow.js')]
        return subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)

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

    def segment(self, label, users, seconds, base, public, shares):
        log(f'구간 {label}: 사용자 {users}명 {seconds}초, 분석 {shares}개, {"공개 주소" if public else "터널"}')
        self.sampler.label = label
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
            reason = self.watch([p], public, label)
            holder['reason'] = reason
            if reason and p.poll() is None:
                log(f'  즉시 중단: {reason} → k6 끔')
                p.send_signal(signal.SIGINT)  # k6는 SIGINT를 받으면 멈추고 요약(handleSummary)을 쓴다
                try:
                    p.wait(30)
                except subprocess.TimeoutExpired:
                    p.kill()

        wt = threading.Thread(target=guard, daemon=True)
        wt.start()
        try:
            out, _ = p.communicate(timeout=seconds + 120)
        except subprocess.TimeoutExpired:
            p.kill()
            out = (p.communicate()[0] or '') + '\n[t91] k6가 시간 안에 끝나지 않아 멈춤'
        wt.join(timeout=10)
        reason = holder.get('reason')
        t_flow = time.time()
        jobs, capped, waited = [], False, 0
        if shares and not reason:
            self._waiting = True
            wt2 = threading.Thread(target=lambda: holder.update(reason2=self.watch([], public, label)), daemon=True)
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
        t1 = time.time()
        (self.out / f'k6-{label}.log').write_text(self.mask(out), encoding='utf-8')
        row = {'label': label, 'users': users, 'public': public, 'analyses': shares, 't0': t0, 't_flow_end': t_flow, 't1': t1,
               't0_kst': datetime.fromtimestamp(t0, KST).strftime('%H:%M:%S'), 't1_kst': datetime.fromtimestamp(t1, KST).strftime('%H:%M:%S'),
               'flow': k6_values(self.out / f'k6-{label}.json'), 'shares': share_res,
               'jobs': [{k: v for k, v in j.items() if k != 'url'} for j in jobs], 'job_wait_s': waited, 'job_wait_capped': capped,
               'server_flow': server_window(self.sampler.window(t0, t_flow)), 'server_all': server_window(self.sampler.window(t0, t1)),
               'stop_condition': reason}
        row['fails'] = judge(row)
        row['passed'] = not row['fails'] and not reason
        f, s = row['flow'], row['server_all']
        log(f'  {label}: 요청 {f.get("requests")} 성공 {f.get("ok")} 429 {f.get("c429")} 503 {f.get("c503")} 5xx {f.get("c5xx")}'
            f' 응답없음 {f.get("timeout")} p95 {f.get("p95_ms") or 0:.0f}ms | 공유 {[x["status"] for x in share_res]}'
            f' 작업 {[j["status"] for j in jobs]} | CPU {s.get("cpu_busy_pct")}% sshd {s.get("sshd_cores")}코어'
            f' 남은 메모리 최저 {s.get("mem_avail_min_mib")}MiB → {"통과" if row["passed"] else "실패: " + "; ".join(row["fails"] + ([reason] if reason else []))}')
        return row

    def run(self, parts):
        stages = [int(x) for x in self.a.stages.split(',')]
        cooldown = self.a.cooldown
        no_analysis = self.a.no_analysis
        self.meta['options'] = {'parts': sorted(parts), 'stages': stages, 'cooldown_s': cooldown, 'no_analysis': no_analysis,
                                'stage_seconds': STAGE_SECONDS, 'alt_ratio': self.a.alt_ratio, 'google_cap': self.a.google_cap}
        sql = (HERE / 'sql' / 'precheck.sql').read_text(encoding='utf-8')
        self.meta['precheck_at_start'] = {r[0]: r[1] for r in query(self.a.env_file, sql) if len(r) >= 2}
        # seed가 여행에 넣은 장소(--place-pool-days·--place-pool-max의 결과). 30일이 지난 사진 검색은 국내 재검색(카카오·Gemini) 대상이다.
        pool = query(self.a.env_file, f"""select count(distinct tp.google_place_id),
            count(distinct tp.google_place_id) filter (where s.checked_at <= (now() at time zone 'Asia/Seoul') - interval '30 days')
            from trip_places tp join itineraries i on i.id = tp.itinerary_id join trips t on t.id = i.trip_id
            join users u on u.id = t.user_id
            left join places p on p.google_place_id = tp.google_place_id left join place_photo_searches s on s.place_id = p.id
            where u.provider = '{prod_db.PROVIDER}'""")
        self.meta['trip_place_pool'] = {'places': int(pool[0][0]), 'photo_older_30d': int(pool[0][1])}
        pre = self.meta['precheck_at_start']
        if pre.get('jobs_in_progress') != '0' or int(pre.get('cached_place_pool') or 0) < prod_db.MIN_PLACE_POOL:
            raise RuntimeError(f'시작 조건 아님: 진행 중 작업 {pre.get("jobs_in_progress")}, 캐시 장소 {pre.get("cached_place_pool")}')
        self.save()
        if not no_analysis:
            self.pick_videos()  # 토큰을 만들기 전에 고른다(12-15 첫 실행은 여기서 멈춰 토큰 파일이 남았다)
        try:
            flow_tokens, self.share_tokens, users = mint_tokens(self.ssh, self.a.env_file, self.private)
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
            if 'check' in parts:
                row = self.segment('check-u1', 1, CHECK_SECONDS, tunnel_base, False, 0)
                self.meta['check'] = row
                self.save()
                if row['stop_condition'] or row['fails']:
                    self.meta['stopped'] = f'확인 실행에서 멈춤: {row["stop_condition"] or row["fails"]}'
                    return
                time.sleep(cooldown)
            if 'compare' in parts:
                self.meta['compare'] = []
                for label, base, public in (('cmp-public-u10', self.a.public_base, True), ('cmp-tunnel-u10', tunnel_base, False)):
                    row = self.segment(label, 10, STAGE_SECONDS, base, public, 0)
                    self.meta['compare'].append(row)
                    self.save()
                    if row['stop_condition']:
                        self.meta['stopped'] = f'{label}에서 즉시 중단: {row["stop_condition"]}'
                        return
                    time.sleep(cooldown)
            if 'stages' in parts:
                for n in stages:
                    # --no-analysis: 공유를 보내지 않아 Gemini를 부르지 않는다(2차 측정, 웹 요청 한계만 본다)
                    shares = 0 if no_analysis else min(n // 10, MAX_SHARES)
                    row = self.segment(f'stage-u{n}', n, STAGE_SECONDS, tunnel_base, False, shares)
                    self.meta['stages'].append(row)
                    self.save()
                    if not row['passed']:
                        self.meta['stopped'] = f'{n}명에서 멈춤: ' + '; '.join(row['fails'] + ([row['stop_condition']] if row['stop_condition'] else []))
                        break
                    self.sampler.label = f'cooldown-u{n}'
                    time.sleep(cooldown)
                passed = [r['users'] for r in self.meta['stages'] if r['passed']]
                self.meta['max_users_passed'] = max(passed) if passed else 0
        finally:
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
        t1 = now_kst()
        self.meta['ended_kst'] = t1
        try:
            self.meta['gemini_total'] = gemini_since(self.a.env_file, self.t0_kst)
            self.meta['google_total'] = google_since(self.a.env_file, self.t0_kst)
            self.meta['external_calls'] = calls_by_provider(self.a.env_file, self.t0_kst, '2999-01-01')
        except Exception as e:
            self.meta['gemini_total_error'] = str(e)
        start = int(min([r['t0'] for r in self.all_rows()] or [time.time() - 60])) - 60
        end = int(time.time())
        gc = self.ssh.run('sudo tail -n 30000 /opt/trova-backend/gc-logs/gc.log', timeout=120).stdout
        with gzip.open(self.out / 'gc.log.gz', 'wt', encoding='utf-8') as f:
            f.write(self.mask(gc))
        patterns = {'error': ' ERROR ', 'warn': ' WARN ', 'server_busy': 'SERVER_BUSY', 'heavy_reject': 'HeavyWork',
                    'gemini_429': 'RESOURCE_EXHAUSTED', 'http_429': ' 429', 'oom': 'OutOfMemory'}
        counts = {}
        for k, pat in patterns.items():
            r = self.ssh.run(f"journalctl -u trova-backend --since @{start} --until @{end} --no-pager | grep -c -- '{pat}' || true", timeout=120)
            counts[k] = int((r.stdout.strip() or '0').splitlines()[-1])
        self.meta['app_log_counts'] = {'since_epoch': start, 'until_epoch': end, **counts}
        # -o cat: journald 머리(시각·호스트 이름)를 빼고 앱 줄만 남긴다
        errs = self.ssh.run(f"journalctl -u trova-backend --since @{start} --until @{end} --no-pager -o cat | grep -E ' (ERROR|WARN) ' | tail -n 300 || true", timeout=120).stdout
        (self.out / 'app-log-warn-error-masked.txt').write_text(self.mask(errs), encoding='utf-8')

    def all_rows(self):
        rows = list(self.meta.get('compare') or []) + list(self.meta['stages'])
        if self.meta.get('check'):
            rows.insert(0, self.meta['check'])
        return rows


def judge(row):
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


# ---------- 보고서 ----------

def fmt_s(ms):
    return f'{ms / 1000:.2f}' if ms is not None else '-'


def report(out):
    meta = json.loads((out / 'meta.json').read_text(encoding='utf-8'))
    lines = ['# T91 결과 요약(자동 생성)', '', f'- 시작 {meta.get("started_kst")} / 끝 {meta.get("ended_kst")} (KST)',
             f'- 버틴 최대 사용자: {meta.get("max_users_passed")}명', f'- 멈춘 이유: {meta.get("stopped") or "없음(마지막 단계까지 통과)"}',
             f'- Gemini(시작 뒤): {meta.get("gemini_total")}', f'- Google 장소(시작 뒤): {meta.get("google_total")}',
             f'- 시작 때 확인값: {meta.get("precheck_at_start")}',
             f'- 실행 옵션: {meta.get("options")}', f'- 여행 장소: {meta.get("trip_place_pool")}', '',
             '| 구간 | 경로 | 사용자 | 분석 | 판정 | 요청 | 성공 | p50 초 | p95 초 | p99 초 | 5xx | 응답 없음 | 503 | 429 | 4xx | SSE 유지 | 분석 결과 | 서버 CPU % | steal % | java 코어 | sshd 코어 | caddy 코어 | 남은 메모리 최저 MiB | 서비스 메모리 최대 MiB | swap 최대 MiB | 파이썬 최대 |',
             '|' + '---|' * 26]
    rows = ([meta['check']] if meta.get('check') else []) + (meta.get('compare') or []) + meta.get('stages', [])
    for r in rows:
        f, s = r['flow'], r['server_all']
        jobs = ', '.join(f'{j["status"]} {j["secs"]:.0f}초' for j in r['jobs']) or '-'
        verdict = '통과' if r['passed'] else '실패'
        lines.append(f'| {r["label"]} | {"공개" if r["public"] else "터널"} | {r["users"]} | {r["analyses"]} | {verdict} | {f.get("requests")} | {f.get("ok")} |'
                     f' {fmt_s(f.get("p50_ms"))} | {fmt_s(f.get("p95_ms"))} | {fmt_s(f.get("p99_ms"))} | {f.get("c5xx", 0) + f.get("sse_bad", {}).get("c5xx", 0)} |'
                     f' {f.get("timeout")} | {f.get("c503")} | {f.get("c429")} | {f.get("c4xx")} | {f.get("sse_held")} | {jobs} |'
                     f' {s.get("cpu_busy_pct")} | {s.get("cpu_steal_pct")} | {s.get("java_cores")} | {s.get("sshd_cores")} | {s.get("caddy_cores")} |'
                     f' {s.get("mem_avail_min_mib")} | {s.get("service_mem_max_mib")} | {s.get("swap_used_max_mib")} | {s.get("python_max")} |')
    lines += ['', '## 실패·중단 사유', '']
    for r in rows:
        if not r['passed']:
            lines.append(f'- {r["label"]}: ' + '; '.join(r['fails'] + ([r['stop_condition']] if r['stop_condition'] else [])))
    lines += ['', '## 단계별 요청 종류(p95 초 / 수 / 503 / 429 / 응답 없음)', '']
    for r in rows:
        bs = r['flow'].get('by_step', {})
        parts = [f'{k} {fmt_s(v["p95_ms"])}/{v["count"]}/{v["c503"]}/{v["c429"]}/{v["timeout"]}' for k, v in bs.items() if v['count']]
        lines.append(f'- {r["label"]}: ' + ', '.join(parts))
    lines += ['', '## 외부 호출(api_call_logs, 시작 뒤)', '', '| provider | operation | 호출 | 시도 | 실패 |', '|---|---|---|---|---|']
    for c in meta.get('external_calls', []):
        lines.append(f'| {c["provider"]} | {c["operation"]} | {c["calls"]} | {c["attempts"]} | {c["failed"]} |')
    lines += ['', f'앱 로그 건수: {meta.get("app_log_counts")}', '']
    (out / 'summary.md').write_text('\n'.join(lines), encoding='utf-8')
    print('\n'.join(lines))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['precheck', 'seed', 'run', 'report', 'cleanup'])
    ap.add_argument('--env-file')
    ap.add_argument('--ssh-key')
    ap.add_argument('--ssh-host')
    ap.add_argument('--public-base')
    ap.add_argument('--out')
    ap.add_argument('--private')
    ap.add_argument('--parts', default='check,compare,stages')
    ap.add_argument('--stages', default=','.join(str(n) for n in STAGES), help='단계별 사용자 수, 예: 50,75,100')
    ap.add_argument('--cooldown', type=int, default=COOLDOWN, help='단계 사이 쉬는 초')
    ap.add_argument('--no-analysis', action='store_true', help='영상 분석(공유)을 보내지 않는다. 판정에서 분석 기준이 빠진다')
    ap.add_argument('--alt-ratio', type=float, default=ALT_RATIO, help='세션마다 대안 찾기를 부를 비율(flow.js ALT_RATIO). T88 원래 값 0.15')
    ap.add_argument('--google-cap', type=int, default=GOOGLE_MAX_CALLS, help='시작 뒤 google-places 호출이 이 수에 닿으면 즉시 중단')
    ap.add_argument('--place-pool-days', type=int, default=prod_db.PLACE_POOL_DAYS,
                    help='seed: 사진 검색이 이 일수 안인 장소만 쓴다. 30일을 넘기면 오래된 사진은 다시 검색된다(README "3차")')
    ap.add_argument('--place-pool-max', type=int, default=prod_db.PLACE_POOL_MAX, help='seed: 여행에 돌려 쓸 장소 최대 수')
    a = ap.parse_args()
    if not 0 <= a.alt_ratio <= 1 or a.google_cap < 1:
        ap.error('--alt-ratio는 0~1, --google-cap은 1 이상')
    if a.cmd == 'precheck':
        sql = (HERE / 'sql' / 'precheck.sql').read_text(encoding='utf-8')
        for r in query(a.env_file, sql):
            print(' | '.join(r))
        return 0
    if a.cmd in ('seed', 'cleanup'):
        body = "set statement_timeout = '60s';\n" + (prod_db.seed_sql(a.place_pool_days, a.place_pool_max) if a.cmd == 'seed' else prod_db.CLEANUP)
        return prod_db.run(a.env_file, body)
    if a.cmd == 'report':
        report(Path(a.out).resolve())
        return 0
    run = Run(a)

    def on_signal(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, on_signal)
    run.run(set(a.parts.split(',')))
    report(run.out)
    return 0


if __name__ == '__main__':
    sys.exit(main())

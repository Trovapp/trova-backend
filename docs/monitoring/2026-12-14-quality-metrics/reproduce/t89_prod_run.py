#!/usr/bin/env python3
"""T89 운영 측정: 정답지 100개(videos.csv selected=Y)를 테스트 계정으로 운영 /api/shares에 reanalyze=true로 넣는다.

- 동시 1개, 30초 간격. 처음에 동시 2개로 돌렸다가 분석 뒤 자동 일정 초안에서 Gemini 429가 1건 나서 바꿨다.
- 테스트 계정을 돌아가며 쓴다(계정당 주 10건 한도 app.quota.shares-per-week 때문에 60개). ID는 --users로 넘긴다.
- 토큰은 서버 안에서 만들고 출력·저장하지 않는다(50분마다 다시 만든다).
- 멈춤 조건: 시작 뒤 Gemini 호출 기록이 GEMINI_CAP 이상, 또는 429/한도 오류가 한 번이라도 보이면 새로 넣지 않는다.
- 결과: OUT/raw/<번호>_r1.json. eval/extraction/run.py와 같은 모양이라 score.py로 채점한다.
- 운영 데이터는 지우지 않는다(테스트 계정에 남음).

레포에 남긴 사본이다. 실제 실행본과 다른 점: 서버 주소는 TROVA_BASE_URL 환경 변수, 레포·출력 폴더·DB 설정 경로·계정 ID는 인자로 받는다.
서버 SSH 정보는 원래대로 devflow 설정 파일(~/.config/devflow/trova-backend.json의 deploy)에서 읽는다.
사용: TROVA_BASE_URL=https://<운영 주소> python t89_prod_run.py --repo <레포> --out <출력 폴더> --db-env <DB 접속 .env> --users <ID,ID,...> [--only 1,2]
"""
import argparse, ast, csv, json, os, queue, subprocess, sys, threading, time, urllib.error, urllib.request
from pathlib import Path

BASE = os.environ.get('TROVA_BASE_URL', 'https://<운영 서버 주소>')
GEMINI_CAP = 590
CONF = json.load(open(os.path.expanduser('~/.config/devflow/trova-backend.json')))['deploy']
HOST, KEY = CONF['host'], os.path.expanduser(CONF['sshKey'])
DBPY = os.path.expanduser('~/.config/devflow/trova/venv/bin/python')
DBQ = os.path.expanduser('~/.config/devflow/trova/dbq.py')
JOB_TIMEOUT = 1200

# main()에서 인자로 채운다.
REPO = OUT = DBENV = None
USERS = []

MINT = r'''
import base64, hashlib, hmac, json, time
secret = None
for line in open('/opt/trova-backend/.env', encoding='utf-8'):
    if line.startswith('JWT_SECRET='):
        secret = line.split('=', 1)[1].strip().strip('"').strip("'")
b64 = lambda v: base64.urlsafe_b64encode(v).rstrip(b'=').decode()
now = int(time.time())
for uid in %s:
    head = b64(b'{"alg":"HS256","typ":"JWT"}') + '.' + b64(json.dumps({'sub': str(uid), 'iat': now, 'exp': now + 3600}).encode())
    print('%%d %%s' %% (uid, head + '.' + b64(hmac.new(secret.encode(), head.encode(), hashlib.sha256).digest())))
'''

lock = threading.Lock()
tokens, minted_at = {}, [0.0]
stop = threading.Event()
# 두 값 모두 한국 시각이다. DB api_call_logs.created_at이 시간대 없는 한국 시각이라 그에 맞춘다.
started_kst = [None]  # 측정 첫 시작 시각. Gemini 호출 수는 이 뒤부터 센다
resume_kst = [None]  # 이번 실행 시작 시각. 한도 오류는 이 뒤부터 센다


def log(msg):
    line = time.strftime('%H:%M:%S ') + msg
    print(line, flush=True)
    with open(OUT / 'progress.log', 'a', encoding='utf-8') as f:
        f.write(line + '\n')


def token(uid):
    with lock:
        if time.time() - minted_at[0] > 3000:
            r = subprocess.run(['ssh', '-i', KEY, '-o', 'BatchMode=yes', HOST, 'sudo python3 -'],
                               input=MINT % USERS, text=True, capture_output=True)
            if r.returncode != 0:
                raise RuntimeError('토큰 만들기 실패: ' + r.stderr.strip()[:200])
            tokens.clear()
            for line in r.stdout.split('\n'):
                parts = line.split(' ')
                if len(parts) == 2 and parts[0].isdigit():
                    tokens[int(parts[0])] = parts[1]
            minted_at[0] = time.time()
        return tokens[uid]


def api(method, path, uid, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method,
                                 headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token(uid)})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors='replace')
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw[:300]


def sql(q):
    r = subprocess.run([DBPY, DBQ, DBENV, q], text=True, capture_output=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip()[-300:])
    return [ast.literal_eval(line) for line in r.stdout.splitlines() if line.startswith('(')]  # dbq는 튜플 repr을 줄마다 출력


def gemini_guard():
    total = sql("select coalesce(sum(greatest(attempts, 1)), 0) from api_call_logs where provider ilike 'gemini%%' and created_at >= '%s'"
                % started_kst[0])[0][0]
    limited = sql("select count(*) from api_call_logs where provider ilike 'gemini%%' and created_at >= '%s' and (error_message ilike '%%429%%' "
                  "or error_message ilike '%%RESOURCE_EXHAUSTED%%' or error_message ilike '%%quota%%')" % resume_kst[0])[0][0]
    return total, limited


def wait_job(uid, job_id):
    t0 = time.time()
    while time.time() - t0 < JOB_TIMEOUT:
        st, jobs = api('GET', '/api/places/pending', uid)
        job = next((j for j in (jobs or []) if isinstance(j, dict) and j.get('jobId') == job_id), None) if st == 200 else None
        if st == 200 and job is None:
            return {'status': 'DONE_OR_GONE'}
        if job and job.get('status') == 'FAILED':
            return {'status': 'FAILED', 'failureReason': job.get('failureReason')}
        time.sleep(5)
    return {'status': 'TIMEOUT'}


def collect(job_id, uid):
    j = sql("select status, error_message, extract(epoch from (updated_at - created_at))::float8 from processing_jobs where id=%d and user_id=%d"
            % (job_id, uid))
    p = sql("select place_name, region, category, latitude::float8, longitude::float8, address, road_address, kakao_place_url "
            "from saved_places where processing_job_id=%d and user_id=%d order by id" % (job_id, uid))
    keys = ['name', 'region', 'category', 'latitude', 'longitude', 'address', 'road_address', 'kakao_place_url']
    job = {'status': j[0][0], 'error_message': j[0][1], 'db_seconds': float(j[0][2]) if j[0][2] is not None else None} if j else None
    return {'job': job, 'places': [dict(zip(keys, row)) for row in p]}


def worker(wid, q):
    while not stop.is_set():
        try:
            idx, v = q.get_nowait()
        except queue.Empty:
            return
        no = int(v['video_no'])
        uid = USERS[idx % len(USERS)]
        total, limited = gemini_guard()
        if limited or total >= GEMINI_CAP:
            log(f'멈춤: Gemini 시작 뒤 {total}회, 한도 오류 {limited}건, 영상 {no}부터 넣지 않음')
            stop.set()
            return
        t0 = time.time()
        for k in range(5):
            st, body = api('POST', '/api/shares', uid, {'url': v['url'], 'reanalyze': True})
            if st != 429:
                break
            log(f'영상 {no}: 계정 주간 한도 429, 다음 계정')
            uid = USERS[(USERS.index(uid) + 7) % len(USERS)]
        rec = {'video_no': no, 'repeat': 1, 'url': v['url'], 'platform': v['platform'], 'user_id': uid, 'submit_status': st,
               'submitted_at': time.strftime('%Y-%m-%dT%H:%M:%S')}
        if st == 429:
            rec['result'] = 'SUBMIT_429'
            log(f'멈춤: 영상 {no} 넣기 429')
            stop.set()
        elif st not in (200, 202) or not isinstance(body, dict) or 'jobId' not in body:
            rec.update({'result': 'SUBMIT_FAILED', 'response': body})
        else:
            rec['job_id'] = body['jobId']
            rec['wait'] = wait_job(uid, body['jobId'])
            rec['wall_seconds'] = round(time.time() - t0, 1)
            rec.update(collect(body['jobId'], uid))
        (OUT / 'raw' / f'{no:02d}_r1.json').write_text(json.dumps(rec, ensure_ascii=False, indent=2, default=str))
        log(f'[w{wid}] 영상 {no} ({v["platform"]}): {rec.get("wait", {}).get("status", rec.get("result"))}, '
            f'장소 {len(rec.get("places", []))}곳, {rec.get("wall_seconds")}초, Gemini 누적 {total}')
        time.sleep(30)


def main():
    global REPO, OUT, DBENV, USERS
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', required=True, help='eval/extraction/videos.csv가 있는 레포 폴더')
    ap.add_argument('--out', required=True, help='결과 폴더')
    ap.add_argument('--db-env', required=True, help='dbq.py가 읽는 DB 접속 .env 경로')
    ap.add_argument('--users', required=True, help='테스트 계정 ID, 반점으로 구분')
    ap.add_argument('--only')
    ap.add_argument('--resume', action='store_true')
    a = ap.parse_args()
    REPO, OUT, DBENV = Path(a.repo), Path(a.out), a.db_env
    USERS = [int(x) for x in a.users.split(',')]
    (OUT / 'raw').mkdir(parents=True, exist_ok=True)
    rows = [r for r in csv.DictReader(open(REPO / 'eval/extraction/videos.csv', encoding='utf-8')) if r['selected'].strip().upper() == 'Y']
    if a.only:
        keep = {int(x) for x in a.only.split(',')}
        rows = [r for r in rows if int(r['video_no']) in keep]
    meta_f = OUT / 'meta.json'
    meta = json.loads(meta_f.read_text()) if meta_f.exists() else {}
    resume_kst[0] = time.strftime('%Y-%m-%d %H:%M:%S')  # 이 Mac의 지역 시각(한국 시각)
    # meta.json의 'started_utc' 키는 이름과 달리 한국 시각을 담는다. 이미 남은 기록과 맞추려고 키 이름은 그대로 둔다.
    # 처음 실행이면 UTC로 읽은 뒤(+00 표시) 9시간을 더해 한국 시각으로 바꾼다.
    started_kst[0] = meta.get('started_utc') or time.strftime('%Y-%m-%d %H:%M:%S+00', time.gmtime())
    if started_kst[0].endswith('+00'):
        import datetime as _dt
        started_kst[0] = (_dt.datetime.strptime(started_kst[0][:19], '%Y-%m-%d %H:%M:%S') + _dt.timedelta(hours=9)).strftime('%Y-%m-%d %H:%M:%S')
    meta.update({'started_utc': started_kst[0], 'time_note': 'started_utc 값은 한국 시각(DB 칸과 같음)', 'commit': 'aa4fd8d8',
                 'users': f'테스트 계정 {len(USERS)}개', 'gemini_cap': GEMINI_CAP,
                 'target': 'prod /api/shares reanalyze=true', 'videos': len(rows)})
    meta_f.write_text(json.dumps(meta, ensure_ascii=False, indent=2))
    q = queue.Queue()
    for i, r in enumerate(rows):
        if (OUT / 'raw' / f"{int(r['video_no']):02d}_r1.json").exists():
            continue
        q.put((i, r))
    log(f'시작: 영상 {q.qsize()}개, 동시 1, 30초 간격, Gemini 상한(재시도 포함) {GEMINI_CAP}(시작 {started_kst[0]} 한국 시각 이후)')
    ts = [threading.Thread(target=worker, args=(w, q)) for w in (1,)]
    for t in ts:
        t.start()
        time.sleep(3)
    for t in ts:
        t.join()
    total, limited = gemini_guard()
    log(f'끝: 결과 {len(list((OUT / "raw").glob("*.json")))}개, Gemini 시작 뒤 {total}회, 한도 오류 {limited}건')


if __name__ == '__main__':
    main()

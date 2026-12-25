#!/usr/bin/env python3
"""운영에 닿지 않는 확인: 판정·중단 조건·B 시작 조건·503 사유 나누기를 가짜 값으로 본다. 파일을 쓰지 않는다.

usage: python selftest.py
12월 15일 2차 원본(raw-web)이 있으면 남은 메모리 최저와 요청별 값 유무도 계산해 출력한다.
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_prod_capacity as r  # noqa: E402

checks = []


def check(name, cond):
    checks.append((name, bool(cond)))
    print(('통과 ' if cond else '실패 ') + name)


def sample(avail=150 * 1024, swap_free=1900 * 1024, pid='100', restarts='0', active='active'):
    return {'availKiB': avail, 'swapFreeKiB': swap_free, 'pid': pid, 'restarts': restarts, 'active': active}


def flow(requests=1000, ok=None, **cls):
    f = {'requests': requests, 'ok': requests if ok is None else ok, 'sse_bad': {c: 0 for c in r.CLASSES}}
    for c in ['c4xx', 'c429', 'c503', 'c5xx', 'timeout']:
        f[c] = cls.get(c, 0)
    return f


def stage(users=100, passed=True, mem=130.0, f=None, stop=None):
    return {'users': users, 'passed': passed, 'fails': [], 'stop_condition': stop, 'flow': f or flow(),
            'server_all': {'mem_avail_min_mib': mem}}


base = sample()
# 즉시 중단(서버)
check('남은 메모리 79MiB면 중단', r.local_stop(sample(avail=79 * 1024), base))
check('남은 메모리 80MiB면 계속', r.local_stop(sample(avail=80 * 1024), base) is None)
check('swap 201MiB 늘면 중단', r.local_stop(sample(swap_free=base['swapFreeKiB'] - 201 * 1024), base))
check('PID가 바뀌면 중단(앱 재시작)', r.is_app_down(r.local_stop(sample(pid='200'), base)))
check('재시작 수가 바뀌면 중단', r.is_app_down(r.local_stop(sample(restarts='1'), base)))
check('active가 아니면 중단', r.local_stop(sample(active='activating'), base))
check('health 연속 2번 실패 이유도 앱 이상으로 본다', r.is_app_down('health가 UP이 아님(연속 2번)'))
check('샘플이 없으면 판단하지 않음', r.local_stop(None, base) is None)
# 즉시 중단(외부 호출)
g0 = {'calls': 0, 'attempts': 0, 'c429': 0}
check('Google 1건이면 중단', r.external_stop(g0, {'calls': 1, 'attempts': 1}))
check('Google 0건이면 계속', r.external_stop(g0, {'calls': 0, 'attempts': 0}) is None)
check('Google 호출 0인데 시도만 1이어도 중단', r.external_stop(g0, {'calls': 0, 'attempts': 1}))
check('Gemini 429 1건이면 중단', r.external_stop({'calls': 3, 'attempts': 3, 'c429': 1}, {'calls': 0, 'attempts': 0}))
check('Gemini 시도 150이면 중단', r.external_stop({'calls': 100, 'attempts': 150, 'c429': 0}, {'calls': 0, 'attempts': 0}))
check('Gemini 시도 149면 계속', r.external_stop({'calls': 100, 'attempts': 149, 'c429': 0}, {'calls': 0, 'attempts': 0}) is None)
check('Google 상한은 1', r.GOOGLE_MAX_CALLS == 1 and r.ALT_RATIO == 0)
# 시작 조건
ready = {'jobs_in_progress': '0', 'loadtest_users': '0', 'loadtest_t107_users': '0', 'cached_place_pool': '4'}
check('시드 전: 계정 0·분석 0·장소 4면 시작', r.precheck_verdict(ready, seeded=False) == [])
check('시드 전: 진행 중 분석 1이면 시작 안 함', r.precheck_verdict({**ready, 'jobs_in_progress': '1'}, seeded=False))
left_old = {**ready, 'loadtest_users': '50'}
check('시드 전: 다른 시험 계정 50·t107 0이면 시작', r.precheck_verdict(left_old, seeded=False) == [])
check('시드 전: 다른 시험 계정 50이면 경고 한 줄', len(r.precheck_warnings(left_old)) == 1 and '50명' in r.precheck_warnings(left_old)[0])
check('시드 전: 다른 시험 계정이 없으면 경고 없음', r.precheck_warnings(ready) == [])
check('시드 전: 남은 t107 계정이 있으면 시작 안 함', r.precheck_verdict({**left_old, 'loadtest_users': '51', 'loadtest_t107_users': '1'}, seeded=False))
seeded = {**ready, 'loadtest_users': '215', 'loadtest_t107_users': '215'}
check('run 시작: 시드 215명이면 시작', r.precheck_verdict(seeded, seeded=True) == [])
check('run 시작: 다른 시험 계정 50이 남아 있어도 t107 215면 시작', r.precheck_verdict({**seeded, 'loadtest_users': '265'}, seeded=True) == [])
check('run 시작: t107이 215가 아니면 시작 안 함', r.precheck_verdict({**seeded, 'loadtest_users': '264', 'loadtest_t107_users': '214'}, seeded=True))
check('verify-cleanup은 전체 시험 계정 수를 판정에서 뺀다', 'loadtest_users' in r.VERIFY_CLEANUP_SHOW_ONLY
      and 'loadtest_t107_users' not in r.VERIFY_CLEANUP_SHOW_ONLY)
check('seed SQL은 이번 시험 계정만 검사', "provider = 'loadtest-t107') then raise" in r.prod_db.seed_sql() and "like 'loadtest%'" not in r.prod_db.seed_sql())
check('cleanup SQL은 이번 시험 계정만 지움', "where provider = 'loadtest-t107'" in r.prod_db.CLEANUP
      and 'like' not in r.prod_db.CLEANUP.lower() and r.prod_db.CLEANUP.count('provider') == 2)
check('run 시작: 장소 3곳이면 시작 안 함', r.precheck_verdict({**seeded, 'cached_place_pool': '3'}, seeded=True))
# 버틴다 기준
row = {'flow': flow(), 'server_all': {'pids': ['1'], 'restarts': ['0']}, 'shares': [], 'jobs': [], 'job_wait_capped': False, 'analyses': 0}
check('오류 없으면 통과', r.judge(row) == [])
check('503·429는 판정 실패가 아님', r.judge({**row, 'flow': flow(ok=990, c503=5, c429=5)}) == [])
check('5xx 1건이면 실패', r.judge({**row, 'flow': flow(ok=999, c5xx=1)}))
check('응답 없음 1%면 실패', r.judge({**row, 'flow': flow(ok=990, timeout=10)}))
check('응답 없음 0.9%면 통과', r.judge({**row, 'flow': flow(ok=991, timeout=9)}) == [])
check('PID 두 개면 실패', r.judge({**row, 'server_all': {'pids': ['1', '2'], 'restarts': ['0']}}))
check('분석 실패면 실패', r.judge({**row, 'analyses': 3, 'jobs': [{'status': 'FAILED', 'error': 'x'}, {'status': 'DONE'}, {'status': 'DONE'}]}))
check('분석 접수 2/3이면 실패', r.judge({**row, 'analyses': 3, 'jobs': [{'status': 'DONE'}, {'status': 'DONE'}]}))
# 구간 B 시작 조건
a_ok = {'stages': [stage(10), stage(50), stage(100, mem=130.0)]}
check('B: 100명 통과·오류 0·메모리 130 ≥ 124면 돌림', r.gate_b(a_ok, 124.0) == [])
check('B: 메모리 123 < 124면 안 돌림', r.gate_b({'stages': [stage(100, mem=123.0)]}, 124.0))
check('B: 메모리가 같으면 돌림', r.gate_b({'stages': [stage(100, mem=124.0)]}, 124.0) == [])
check('B: 503 1건(오류)이면 안 돌림', r.gate_b({'stages': [stage(100, f=flow(ok=999, c503=1))]}, 124.0))
check('B: 429 1건(오류)이면 안 돌림', r.gate_b({'stages': [stage(100, f=flow(ok=999, c429=1))]}, 124.0))
sse_err = flow()
sse_err['sse_bad']['c5xx'] = 1
check('B: SSE 5xx 1건이면 안 돌림', r.gate_b({'stages': [stage(100, f=sse_err)]}, 124.0))
check('B: 100명 단계가 없으면(50에서 멈춤) 안 돌림', r.gate_b({'stages': [stage(50, passed=False)], 'stopped': '50명에서 멈춤'}, 124.0))
check('B: A 결과가 없으면 안 돌림', r.gate_b(None, 124.0))
check('B: 기준 메모리를 못 읽으면 안 돌림', r.gate_b(a_ok, None))
# 503 사유
before = r.parse_rejected('\n'.join([
    'trova_admission_rejected_total{application="trova-backend",reason="queue_full"} 0.0',
    'trova_admission_rejected_total{application="trova-backend",reason="wait_timeout"} 2.0',
    'trova_admission_rejected_total{application="trova-backend",reason="interrupted"} 0.0',
    'trova_heavy_rejected_total{application="trova-backend",lane="gap",reason="busy"} 1.0',
    'trova_heavy_rejected_total{application="trova-backend",lane="photo",reason="busy"} 0.0']))
after = r.parse_rejected('\n'.join([
    'trova_admission_rejected_total{application="trova-backend",reason="queue_full"} 4.0',
    'trova_admission_rejected_total{application="trova-backend",reason="wait_timeout"} 9.0',
    'trova_admission_rejected_total{application="trova-backend",reason="interrupted"} 0.0',
    'trova_heavy_rejected_total{application="trova-backend",lane="gap",reason="busy"} 3.0',
    'trova_heavy_rejected_total{application="trova-backend",lane="photo",reason="busy"} 1.0']))
d = r.diff_rejected(before, after)
check('503 사유 차이: 대기 줄 가득 4, 대기 시간 초과 7', d.get('admission/queue_full') == 4 and d.get('admission/wait_timeout') == 7)
check('503 사유 차이: 빈 시간 칸 2, 사진 1', d.get('heavy/gap/busy') == 2 and d.get('heavy/photo/busy') == 1)
rc = r.reason_columns(d)
check('503 사유 표: 서버 합계 14', rc['total'] == 14 and rc['admission'] == [4, 7, 0])
check('카운터를 못 읽으면 unavailable', r.diff_rejected(None, after) == {'unavailable': True} and r.reason_columns({'unavailable': True}) is None)
check('지표 줄이 없으면 못 읽은 것으로 본다', r.parse_rejected('') is None and r.parse_rejected('<html>404</html>') is None)
check('재시작으로 줄어들면 reset', r.diff_rejected(after, before).get('reset'))
# k6 요약 형식
m = {'lat_home': {'values': {'med': 100, 'p(95)': 300}}, 'n_home_me_ok': {'values': {'count': 7}}, 'lat_home_me': {'values': {'med': 50, 'p(95)': 90}}}
check('k6 지표 값 읽기(values 아래)', r.metric_val(m, 'lat_home', 'p(95)') == 300)
check('k6 지표 값 읽기(values 없이 바로)', r.metric_val({'lat_all': {'p(95)': 5}}, 'lat_all', 'p(95)') == 5)
hv = r.home_values(m)
check('홈 요청별 값 읽기', hv and hv['me']['count'] == 7 and hv['me']['p95_ms'] == 90 and hv['trips']['p95_ms'] is None)
check('홈 요청별 지표가 없으면 None', r.home_values({'lat_home': {'values': {}}}) is None)
check('오류율 = 2xx·3xx 아닌 것 / 요청', abs(r.error_rate(flow(ok=990, c503=10)) - 0.01) < 1e-9)
check('구간 고정값', r.SEGMENTS['A']['stages'] == [10, 50, 100] and r.SEGMENTS['A']['cooldown'] == 30 and r.SEGMENTS['B']['stages'] == [200]
      and r.SEGMENTS['C'] == {**r.SEGMENTS['C'], 'stages': [50], 'analyses': 3} and r.STAGE_SECONDS == 180)

# 12월 15일 2차 원본
if (r.BASELINE / 'server-samples.jsonl').exists():
    mn, per = r.samples_mem_min(r.BASELINE / 'server-samples.jsonl')
    print(f'12월 15일 2차 남은 메모리 최저(단계 동안, 원본 샘플 직접 계산): {mn}MiB, 단계별 {per}')
    for lab in ('stage-u50', 'stage-u75', 'stage-u100'):
        mm = r.k6_metrics(r.BASELINE / f'k6-{lab}.json')
        print(f'  {lab}: 요청별 홈 값 {"있음" if r.home_values(mm) else "없음"}, 홈 묶음 중앙값 {r.metric_val(mm, "lat_home", "med")}ms'
              f' p95 {r.metric_val(mm, "lat_home", "p(95)")}ms')
    check('12월 15일 2차 최저를 계산함', mn is not None)

# 12월 9일 시험 계정 정리(cleanup_loadtest_1209.py): 범위는 provider = 'loadtest' 정확 일치만
import re  # noqa: E402
import cleanup_loadtest_1209 as c9  # noqa: E402

c9_sqls = {'preview': c9.preview_sql(), 'cleanup': c9.cleanup_sql(), 'verify': c9.verify_sql()}
for name, sql in c9_sqls.items():
    providers = re.findall(r"provider\s*(?:=|<>|!=|like|ilike|in|~|similar)\s*[^\s;)]+", sql, re.IGNORECASE)
    check(f'1209 {name}: provider 조건은 모두 정확 일치', providers and all(p == "provider = 'loadtest'" for p in providers))
    check(f'1209 {name}: like·loadtest%·loadtest- 없음', not re.search(r'\blike\b', sql, re.IGNORECASE)
          and 'loadtest%' not in sql and 'loadtest-' not in sql)
check('1209 preview는 읽기 전용 검사를 통과', c9.check_sql(c9_sqls['preview']) is None)
check('1209 verify는 읽기 전용 검사를 통과', c9.check_sql(c9_sqls['verify']) is None)
check('1209 cleanup은 멈춤 조건마다 되돌림', all(f"raise exception 'loadtest stop: {k}'" in c9_sqls['cleanup'] for k, _ in c9.BLOCKERS)
      and "raise exception 'loadtest users not as expected'" in c9_sqls['cleanup'])
order = [t for t, _ in c9.DELETES]
check('1209 지우는 순서: 참조하는 쪽이 먼저', order[-1] == 'users'
      and order.index('trip_places') < order.index('itineraries') < order.index('trips')
      and order.index('notifications') < order.index('itineraries') and order.index('trip_members') < order.index('trips')
      and order.index('trip_replan_jobs') < order.index('trips') and order.index('draft_replay_keys') < order.index('trip_drafts')
      and order.index('bookmarks') < order.index('bookmark_folders')
      and order.index('saved_places') < order.index('processing_jobs') and order.index('video_analysis_results') < order.index('processing_jobs'))
check('1209 preview는 지우는 표마다 센다', all(f"'delete_{t}'" in c9_sqls['preview'] for t in order))
ok_rows = {**{f'guard_{k}_ok': '1' for k, _ in c9.GUARDS}, **{f'block_{k}': '0' for k, _ in c9.BLOCKERS}}
check('1209 판정: 기대값이면 정리해도 됨', c9.preview_verdict(ok_rows) == [])
check('1209 판정: 실제 사용자가 섞인 여행 1개면 멈춤', c9.preview_verdict({**ok_rows, 'block_trips_with_real_member': '1'}))
check('1209 판정: 사용자 수가 50이 아니면 멈춤', c9.preview_verdict({**ok_rows, 'guard_users_ok': '0'}))
check('1209 판정: 값을 못 읽으면 멈춤', c9.preview_verdict({}))
check('1209 verify: 모두 0이면 지워짐', c9.verify_verdict(c9.parse('\n'.join(
    f'{k}|0' for k in ['loadtest_users', 'orphan_itineraries', 'orphan_trip_places'] + [f'orphan_{t}' for t in c9.USER_TABLES]))) == [])
check('1209 verify: 시험 계정 1명이 남으면 남음', c9.verify_verdict({'loadtest_users': '1'}))

bad = [n for n, ok in checks if not ok]
print(f'\n{len(checks) - len(bad)}/{len(checks)} 통과' + (': 실패 ' + ', '.join(bad) if bad else ''))
sys.exit(1 if bad else 0)

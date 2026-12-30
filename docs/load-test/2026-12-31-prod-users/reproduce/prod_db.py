#!/usr/bin/env python3
"""T107 운영 부하 시험용 운영 DB 도구. 테스트 계정(provider='loadtest-t107')만 만들고 지운다.

12월 15일 T91 prod_db.py를 복사해 고쳤다. 바꾼 점:
- Windows 노트북에서 돈다: psql 위치를 Windows 설치 경로에서도 찾고, SQL은 UTF-8 바이트로 넘기고 출력도 UTF-8로 읽는다.
- 흐름 사용자 100명 → 200명(구간 B 200명이 사용자마다 다른 계정을 쓰게). 공유 사용자 15명은 그대로(번호 201~215).
- provider를 loadtest-t91 → loadtest-t107로 바꿨다(12월 15일 측정과 섞이지 않게). 만드는 방법(여행 3일, 캐시 있는 장소만)은 같다.
- seed는 이번 시험 계정(loadtest-t107)이 남아 있거나 진행 중인 분석이 있으면 넣지 않고 멈춘다.
  다른 시험 계정(2026-12-09 provider loadtest 50명 등)은 12월 15일 도구처럼 막지 않는다.

usage: python prod_db.py <mode> <운영 DB 환경 파일>
  ro       표준 입력 SQL을 읽기 전용 트랜잭션으로 실행(monitoring/prod_readonly_psql.py와 같은 감싸기)
  seed     테스트 사용자 215명(흐름 1~200, 공유 201~215)과 흐름 사용자의 여행을 한 트랜잭션으로 넣는다
  ids      테스트 사용자 id·여행 id JSON
  cleanup  테스트 계정과 딸린 데이터만 한 트랜잭션으로 지운다

- 여행 장소는 운영 장소 목록(places) 중 리뷰 요약·전화 확인·25일 안 사진 검색 결과(FOUND)가 이미 있는 곳에만 연결한다.
  장소 상세·사진이 외부 API(Google·Gemini)를 새로 부르지 않게 하려는 것이다(무료 한도·비용 원칙).
- 방문 시각을 넣지 않아 빈 시간 추천은 빈 시간을 찾지 않는다(Google 근처 검색 0회).
- 자격증명은 출력하지 않는다.
"""
import glob
import os
from pathlib import Path
import shutil
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[4] / 'monitoring'))
from prod_readonly_psql import check_sql, pg_env, wrap  # noqa: E402

PROVIDER = 'loadtest-t107'
PREFIX = 'lt107-'
LT = f"provider = '{PROVIDER}'"
FLOW_USERS = 200
SHARE_USERS = 15
# 사진·요약이 저장된 장소 하한(12월 15일과 같음). 25일 창을 넓히지 않는다(넓히면 사진 재검색으로 외부 API를 부를 수 있음).
MIN_PLACE_POOL = 4
PLACE_POOL_DAYS = 25
PLACE_POOL_MAX = 60


def find_psql():
    """PSQL 환경 변수 → PATH → Windows PostgreSQL 설치(번호 큰 것) → Homebrew libpq 순으로 찾는다."""
    found = [os.environ.get('PSQL'), shutil.which('psql')]
    for pattern in (r'C:\Program Files\PostgreSQL\*\bin\psql.exe', r'C:\Program Files (x86)\PostgreSQL\*\bin\psql.exe'):
        found += sorted(glob.glob(pattern), key=lambda p: int(Path(p).parents[1].name) if Path(p).parents[1].name.isdigit() else 0,
                        reverse=True)
    found.append('/opt/homebrew/opt/libpq/bin/psql')
    for candidate in found:
        if candidate and os.path.exists(candidate):
            return candidate
    raise RuntimeError('psql을 찾지 못함(PostgreSQL 설치 또는 PSQL 환경 변수)')


def psql_env(env_file):
    env = {**os.environ, **pg_env(env_file), 'PGCLIENTENCODING': 'UTF8'}
    env.pop('PGOPTIONS', None)
    return env


def psql(env_file, args, sql, capture=True, timeout=120):
    """psql을 실행한다. SQL은 UTF-8 바이트로 넘긴다(Windows에서 줄바꿈·코드 페이지가 바뀌지 않게). 돌려주는 값: (코드, 출력, 오류)."""
    r = subprocess.run([find_psql()] + args, input=sql.encode('utf-8'), env=psql_env(env_file),
                       capture_output=capture, timeout=timeout)
    if not capture:
        return r.returncode, '', ''
    return r.returncode, r.stdout.decode('utf-8', 'replace'), r.stderr.decode('utf-8', 'replace')


def seed_sql(pool_days=PLACE_POOL_DAYS, pool_max=PLACE_POOL_MAX):
    pool_days, pool_max = int(pool_days), int(pool_max)
    if pool_days < 1 or pool_max < MIN_PLACE_POOL:
        raise ValueError(f'장소 기간 {pool_days}일, 최대 {pool_max}곳은 쓸 수 없음')
    return SEED.replace('__POOL_DAYS__', str(pool_days)).replace('__POOL_MAX__', str(pool_max))


N_FROM = len(PREFIX) + 1

SEED = f"""
do $check$ begin
  if exists (select 1 from users where {LT}) then raise exception '{PROVIDER} users already exist'; end if;
  if exists (select 1 from processing_jobs where status in ('PENDING','PROCESSING')) then raise exception 'analysis jobs in progress'; end if;
end $check$;
insert into users (provider, provider_user_id, nickname, created_at)
select '{PROVIDER}', '{PREFIX}'||u, '{PREFIX}'||u, now() from generate_series(1,{FLOW_USERS + SHARE_USERS}) u;
create temp table lt_users on commit drop as
select id, substring(provider_user_id from {N_FROM})::int as n from users where {LT};
create temp table lt_pool on commit drop as
select x.id, x.google_place_id, x.name, x.category, x.latitude, x.longitude, row_number() over (order by x.id) - 1 as k
from (select p.id, p.google_place_id, p.name, p.category, p.latitude, p.longitude
  from places p join place_photo_searches s on s.place_id = p.id
  where p.review_summary is not null and p.phone_checked_at is not null
    and p.latitude is not null and p.longitude is not null
    and s.status = 'FOUND' and s.checked_at > (now() at time zone 'Asia/Seoul') - interval '__POOL_DAYS__ days'
    and exists (select 1 from place_photos ph where ph.place_id = p.id)
  order by s.checked_at desc, p.id limit __POOL_MAX__) x;
do $pool$ begin
  if (select count(*) from lt_pool) < {MIN_PLACE_POOL} then raise exception 'cached place pool too small'; end if;
end $pool$;
insert into trips (user_id,title,start_date,end_date,created_at,updated_at)
select u.id, '{PREFIX}trip', current_date+30, current_date+32, now(), now() from lt_users u where u.n <= {FLOW_USERS};
insert into trip_members (trip_id, user_id, role, joined_at)
select t.id, t.user_id, 'OWNER', t.created_at from trips t join lt_users u on u.id = t.user_id;
insert into itineraries (trip_id,day_number,date)
select t.id, d, t.start_date + (d-1) from trips t join lt_users u on u.id = t.user_id cross join generate_series(1,3) d;
insert into trip_places (itinerary_id,place_name,region,category,latitude,longitude,visit_order,source,google_place_id,created_at)
select i.id, lp.name, 'Korea', lp.category, lp.latitude, lp.longitude, s-1, 'NORMAL', lp.google_place_id, now()
from itineraries i join trips t on t.id = i.trip_id join lt_users u on u.id = t.user_id
cross join generate_series(1,4) s
join lt_pool lp on lp.k = ((u.n * 12 + (i.day_number - 1) * 4 + s) % (select count(*) from lt_pool));
select (select count(*) from users where {LT}) users,
       (select count(*) from lt_pool) place_pool,
       (select count(*) from lt_pool lp join place_photo_searches s on s.place_id = lp.id
          where s.checked_at <= (now() at time zone 'Asia/Seoul') - interval '30 days') pool_photo_older_30d,
       (select count(*) from trips t join users u on u.id = t.user_id where u.{LT}) trips,
       (select count(*) from trip_places tp join itineraries i on i.id = tp.itinerary_id join trips t on t.id = i.trip_id
          join users u on u.id = t.user_id where u.{LT}) trip_places;
"""

IDS = f"""
select coalesce(json_agg(json_build_object('n', substring(u.provider_user_id from {N_FROM})::int, 'userId', u.id, 'tripId',
  (select min(t.id) from trips t where t.user_id = u.id)) order by substring(u.provider_user_id from {N_FROM})::int), '[]')
from users u where u.{LT};
"""

# 순서는 UserAccountService.withdraw와 T74에서 고친 prod_data.py cleanup을 따른다(참조하는 쪽 → 참조되는 쪽). 12월 15일과 같다.
CLEANUP = f"""
create temp table lt_users on commit drop as select id from users where {LT};
create temp table lt_trips on commit drop as select id from trips where user_id in (select id from lt_users);
create temp table lt_jobs on commit drop as select id from processing_jobs where user_id in (select id from lt_users);
delete from notifications where user_id in (select id from lt_users)
  or itinerary_id in (select id from itineraries where trip_id in (select id from lt_trips));
delete from user_preference_signals where user_id in (select id from lt_users);
delete from user_preferences where user_id in (select id from lt_users);
delete from trip_replan_jobs where user_id in (select id from lt_users) or trip_id in (select id from lt_trips);
delete from draft_replay_keys where draft_id in (select id from trip_drafts where user_id in (select id from lt_users));
delete from trip_drafts where user_id in (select id from lt_users);
delete from deferred_draft_requests where user_id in (select id from lt_users);
delete from trip_places where itinerary_id in (select id from itineraries where trip_id in (select id from lt_trips));
delete from itineraries where trip_id in (select id from lt_trips);
delete from trip_activity where trip_id in (select id from lt_trips);
delete from trip_share_links where trip_id in (select id from lt_trips);
delete from trip_members where trip_id in (select id from lt_trips) or user_id in (select id from lt_users);
delete from trips where id in (select id from lt_trips);
delete from bookmarks where user_id in (select id from lt_users);
delete from bookmark_folders where user_id in (select id from lt_users);
delete from saved_places where user_id in (select id from lt_users);
-- 테스트 공유가 만든 분석 재사용 결과(ADR 0067)도 지운다. api_call_logs는 외부 호출 기록이라 남긴다(job_id는 FK가 아님).
delete from video_analysis_results where source_job_id in (select id from lt_jobs);
delete from processing_jobs where id in (select id from lt_jobs);
delete from user_consents where user_id in (select id from lt_users);
delete from share_keys where user_id in (select id from lt_users);
delete from push_subscriptions where user_id in (select id from lt_users);
delete from expo_push_tokens where user_id in (select id from lt_users);
delete from users where id in (select id from lt_users);
select count(*) as remaining_loadtest_t107_users from users where {LT};
"""


def run(env_file, body, tuples_only=False, single=True):
    args = ['-X', '-q', '-v', 'ON_ERROR_STOP=1']
    if single:
        args.append('-1')
    args += ['-A', '-t'] if tuples_only else ['-A', '-F', ' | ']
    code, out, err = psql(env_file, args, body)
    sys.stdout.write(out)
    sys.stderr.write(err)
    return code


def main():
    if len(sys.argv) != 3 or sys.argv[1] not in ('ro', 'seed', 'ids', 'cleanup'):
        print(__doc__, file=sys.stderr)
        return 2
    mode, env_file = sys.argv[1], sys.argv[2]
    if mode == 'ro':
        sql = sys.stdin.read()
        reason = check_sql(sql)
        if reason:
            print(f'거부: {reason}', file=sys.stderr)
            return 2
        return run(env_file, wrap(sql), single=False)
    if mode == 'ids':
        return run(env_file, wrap(IDS), tuples_only=True, single=False)
    sql = seed_sql() if mode == 'seed' else CLEANUP
    return run(env_file, "set statement_timeout = '60s';\n" + sql)


if __name__ == '__main__':
    sys.exit(main())

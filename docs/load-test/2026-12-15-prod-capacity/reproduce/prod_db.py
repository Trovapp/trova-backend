#!/usr/bin/env python3
"""T91 운영 부하 시험용 운영 DB 도구. 테스트 계정(provider='loadtest-t91')만 만들고 지운다.

usage: python3 prod_db.py <mode> <운영 DB 환경 파일>
  ro       표준 입력 SQL을 읽기 전용 트랜잭션으로 실행(monitoring/prod_readonly_psql.py와 같은 감싸기)
  seed     테스트 사용자 115명(흐름 1~100, 공유 101~115)과 흐름 사용자의 여행을 한 트랜잭션으로 넣는다
  ids      테스트 사용자 id·여행 id JSON
  cleanup  테스트 계정과 딸린 데이터만 한 트랜잭션으로 지운다

- 환경 변수 대신 인자로 환경 파일을 받는다(워커 명령 가드가 환경 변수 접두를 막음).
- 여행 장소는 운영 장소 목록(places) 중 리뷰 요약·전화 확인·25일 안 사진 검색 결과(FOUND)가 이미 있는 곳에만 연결한다.
  3차는 run_prod_capacity.py seed --place-pool-days·--place-pool-max로 사진 검색 기간과 장소 수만 넓힌다(이 파일의 seed는 기본값).
  장소 상세·사진이 외부 API(Google·Gemini)를 새로 부르지 않게 하려는 것이다(무료 한도·비용 원칙).
- 방문 시각을 넣지 않아 빈 시간 추천은 빈 시간을 찾지 않는다(Google 근처 검색 0회). 대안 찾기는 Google 근처 검색을 부른다.
- 자격증명은 출력하지 않는다.
"""
import os
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[4] / 'monitoring'))
from prod_readonly_psql import check_sql, find_psql, pg_env, wrap  # noqa: E402

PROVIDER = 'loadtest-t91'
LT = f"provider = '{PROVIDER}'"
FLOW_USERS = 100
SHARE_USERS = 15
# 사진·요약이 저장된 장소 하한. 2026-12-15 precheck에서 25일 안 캐시 장소가 4곳뿐이라 12에서 4로 낮췄다(매니저 지시).
# 창을 넓히면 사진 재검색으로 Google을 부를 수 있어 넓히지 않는다. 여행마다 이 장소들을 돌려 쓴다(4곳이면 3일 모두 같은 4곳이 같은 순서).
# 3차 전 코드 확인(2026-12-15): 사진 검색 FOUND 기록은 국내 경로(카카오 이미지 + Gemini 고르기)만 만든다. 그래서 이 풀은 국내 장소뿐이고,
# 사진 저장 기간 30일(app.photos.kakao-found-ttl-days)이 지난 곳은 Google이 아니라 카카오와 Gemini로 다시 찾는다.
MIN_PLACE_POOL = 4
# 장소 고르기 기본값(1·2차 그대로). 3차는 seed --place-pool-days·--place-pool-max로 넓힌다(README "3차").
PLACE_POOL_DAYS = 25
PLACE_POOL_MAX = 60


def seed_sql(pool_days=PLACE_POOL_DAYS, pool_max=PLACE_POOL_MAX):
    """테스트 계정·여행을 넣는 SQL. 리뷰 요약·전화 확인·사진 검색 FOUND 조건은 그대로 두고 사진 검색 기간과 장소 수만 바꾼다.
    기간 안의 장소가 pool_max보다 많으면 사진 검색이 최근인 곳부터 고른다(오래된 사진 재검색을 줄이려고). 고른 뒤 순서는 id 순."""
    pool_days, pool_max = int(pool_days), int(pool_max)
    if pool_days < 1 or pool_max < MIN_PLACE_POOL:
        raise ValueError(f'장소 기간 {pool_days}일, 최대 {pool_max}곳은 쓸 수 없음')
    return SEED.replace('__POOL_DAYS__', str(pool_days)).replace('__POOL_MAX__', str(pool_max))


SEED = f"""
do $check$ begin
  if exists (select 1 from users where {LT}) then raise exception 'loadtest-t91 users already exist'; end if;
end $check$;
insert into users (provider, provider_user_id, nickname, created_at)
select '{PROVIDER}', 'lt91-'||u, 'lt91-'||u, now() from generate_series(1,{FLOW_USERS + SHARE_USERS}) u;
create temp table lt_users on commit drop as
select id, substring(provider_user_id from 6)::int as n from users where {LT};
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
select u.id, 'lt91-trip', current_date+30, current_date+32, now(), now() from lt_users u where u.n <= {FLOW_USERS};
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
select coalesce(json_agg(json_build_object('n', substring(u.provider_user_id from 6)::int, 'userId', u.id, 'tripId',
  (select min(t.id) from trips t where t.user_id = u.id)) order by substring(u.provider_user_id from 6)::int), '[]')
from users u where u.{LT};
"""

# 순서는 UserAccountService.withdraw와 T74에서 고친 prod_data.py cleanup을 따른다(참조하는 쪽 → 참조되는 쪽).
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
-- 테스트 공유가 만든 분석 재사용 결과(ADR 0067)도 지운다. 원본 작업이 사라진 결과가 남지 않게 한다.
-- api_call_logs는 외부 호출 기록이라 남긴다(job_id는 FK가 아님).
delete from video_analysis_results where source_job_id in (select id from lt_jobs);
delete from processing_jobs where id in (select id from lt_jobs);
delete from user_consents where user_id in (select id from lt_users);
delete from share_keys where user_id in (select id from lt_users);
delete from push_subscriptions where user_id in (select id from lt_users);
delete from expo_push_tokens where user_id in (select id from lt_users);
delete from users where id in (select id from lt_users);
select count(*) as remaining_loadtest_t91_users from users where {LT};
"""


def run(env_file, body, tuples_only=False, single=True):
    env = {**os.environ, **pg_env(env_file)}
    env.pop('PGOPTIONS', None)
    args = [find_psql(), '-X', '-q', '-v', 'ON_ERROR_STOP=1']
    if single:
        args.append('-1')
    args += ['-A', '-t'] if tuples_only else ['-A', '-F', ' | ']
    return subprocess.run(args, input=body, text=True, env=env).returncode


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

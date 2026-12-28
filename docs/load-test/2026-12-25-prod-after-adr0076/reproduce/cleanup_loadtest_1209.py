#!/usr/bin/env python3
"""2026-12-09에 만든 시험 계정(provider가 정확히 'loadtest')과 딸린 데이터만 지우는 사후 정리 도구.

이번 부하 측정(T107)과 무관하다. 12월 9일 시험이 남긴 사용자 50명과 그들이 멤버인 여행 100개를 지운다.

usage: python cleanup_loadtest_1209.py <mode> <운영 DB 환경 파일>
  preview  읽기 전용. 표마다 지워질 행 수, 멈춤 조건(실제 사용자가 섞인 여행 등)을 세고 판정을 낸다
  cleanup  preview 판정이 통과일 때만 한 트랜잭션으로 지운다. DB 안에서도 같은 조건을 다시 보고 아니면 되돌린다
  verify   읽기 전용. 남은 시험 계정과 사용자·여행이 없어진 행을 센다. 모두 0이어야 한다

- 범위는 provider = 'loadtest' 정확 일치 사용자와 그들에게 딸린 행뿐이다. 다른 시험 계정(loadtest-t91, loadtest-t107)은 건드리지 않는다.
- 여행은 시험 계정이 소유자이거나 멤버인 것이다. 그 여행에 실제 사용자가 멤버·소유자로 있거나 실제 사용자의 행이
  그 여행·작업·장소를 참조하면 지우지 않고 멈춘다.
- 지우는 순서는 UserAccountService.withdraw와 같은 폴더 prod_db.py의 CLEANUP을 따른다(참조하는 쪽 → 참조되는 쪽).
  api_call_logs와 admin_action_logs는 사용량·감사 기록이라 남긴다(사용자 FK가 아님).
- 자격증명은 출력하지 않는다.
"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import prod_db  # noqa: E402
from prod_db import check_sql, psql, wrap  # noqa: E402

LT = "provider = 'loadtest'"
EXPECTED_USERS = 50
EXPECTED_TRIPS = 100
CREATED_DATE = '2026-12-09'

# 범위 정의. preview에서는 CTE로, cleanup에서는 같은 이름의 임시 표로 만든다.
SCOPE = [
    ('lu', f"select id from users where {LT}"),
    ('lt', "select t.id from trips t where t.user_id in (select id from lu)"
           " or exists (select 1 from trip_members m where m.trip_id = t.id and m.user_id in (select id from lu))"),
    ('li', "select id from itineraries where trip_id in (select id from lt)"),
    ('lj', "select id from processing_jobs where user_id in (select id from lu)"),
    ('ld', "select id from trip_drafts where user_id in (select id from lu)"),
    ('ls', "select id from saved_places where user_id in (select id from lu)"),
]

# 하나라도 0이 아니면 지우지 않는다(값이 기대와 다르면 멈춤).
GUARDS = [
    ('users', f"(select count(*) from lu) = {EXPECTED_USERS}"),
    ('trips', f"(select count(*) from lt) = {EXPECTED_TRIPS}"),
]
BLOCKERS = [
    ('users_not_created_1209', f"select count(*) from users where {LT} and created_at::date <> date '{CREATED_DATE}'"),
    ('trips_with_real_member', "select count(*) from lt where exists (select 1 from trip_members m"
                               " where m.trip_id = lt.id and m.user_id not in (select id from lu))"),
    ('trips_with_real_owner', "select count(*) from trips t where t.id in (select id from lt) and t.user_id not in (select id from lu)"),
    ('real_notifications_on_trips', "select count(*) from notifications where itinerary_id in (select id from li)"
                                    " and user_id not in (select id from lu)"),
    ('real_replan_jobs_on_trips', "select count(*) from trip_replan_jobs where trip_id in (select id from lt)"
                                  " and user_id not in (select id from lu)"),
    ('real_drafts_on_trips', "select count(*) from trip_drafts where trip_id in (select id from lt)"
                             " and user_id not in (select id from lu)"),
    ('real_saved_places_on_jobs', "select count(*) from saved_places where processing_job_id in (select id from lj)"
                                  " and user_id not in (select id from lu)"),
    ('real_trip_places_on_saved', "select count(*) from trip_places where saved_place_id in (select id from ls)"
                                  " and itinerary_id not in (select id from li)"),
    ('analytics_consents_with_id', "select count(*) from analytics_consents where user_id in (select id from lu)"
                                   " and analytics_id is not null"),
]

# (표, 조건). 이 순서대로 지운다. preview는 같은 조건으로 센다.
DELETES = [
    ('notifications', "user_id in (select id from lu) or itinerary_id in (select id from li)"),
    ('user_preference_signals', "user_id in (select id from lu)"),
    ('user_preferences', "user_id in (select id from lu)"),
    ('trip_replan_jobs', "user_id in (select id from lu) or trip_id in (select id from lt)"),
    ('draft_replay_keys', "draft_id in (select id from ld)"),
    ('trip_drafts', "id in (select id from ld)"),
    ('deferred_draft_requests', "user_id in (select id from lu)"),
    ('trip_places', "itinerary_id in (select id from li)"),
    ('itineraries', "id in (select id from li)"),
    ('trip_activity', "trip_id in (select id from lt)"),
    ('trip_share_links', "trip_id in (select id from lt)"),
    ('trip_members', "trip_id in (select id from lt) or user_id in (select id from lu)"),
    ('trips', "id in (select id from lt)"),
    ('bookmarks', "user_id in (select id from lu)"),
    ('bookmark_folders', "user_id in (select id from lu)"),
    ('saved_places', "id in (select id from ls)"),
    ('video_analysis_results', "source_job_id in (select id from lj)"),
    ('processing_jobs', "id in (select id from lj)"),
    ('user_consents', "user_id in (select id from lu)"),
    ('analytics_consents', "user_id in (select id from lu)"),
    ('share_keys', "user_id in (select id from lu)"),
    ('push_subscriptions', "user_id in (select id from lu)"),
    ('expo_push_tokens', "user_id in (select id from lu)"),
    ('users', "id in (select id from lu)"),
]

# 정리 뒤: 시험 계정 수와 사용자·여행·일정이 없어진 행. 모두 0이어야 한다.
USER_TABLES = ['trips', 'trip_members', 'trip_replan_jobs', 'trip_drafts', 'deferred_draft_requests', 'notifications',
               'user_preference_signals', 'user_preferences', 'bookmarks', 'bookmark_folders', 'saved_places',
               'processing_jobs', 'user_consents', 'analytics_consents', 'share_keys', 'push_subscriptions',
               'expo_push_tokens']


def _rows(pairs):
    return '\nunion all '.join(f"select '{k}' as k, ({q})::text as v" for k, q in pairs)


def preview_sql():
    ctes = ',\n'.join(f'{name} as ({q})' for name, q in SCOPE)
    guards = [(f'guard_{k}_ok', f"select count(*) where {cond}") for k, cond in GUARDS]
    counts = [(f'delete_{t}', f"select count(*) from {t} where {w}") for t, w in DELETES]
    return f"with {ctes}\n{_rows(guards + [(f'block_{k}', q) for k, q in BLOCKERS] + counts)};"


def cleanup_sql():
    temps = '\n'.join(f'create temp table {name} on commit drop as {q};' for name, q in SCOPE)
    checks = '\n'.join([f"  if not ({cond}) then raise exception 'loadtest {k} not as expected'; end if;" for k, cond in GUARDS]
                       + [f"  if ({q}) > 0 then raise exception 'loadtest stop: {k}'; end if;" for k, q in BLOCKERS])
    deletes = '\n'.join(f'delete from {t} where {w};' for t, w in DELETES)
    return (f"{temps}\ndo $check$ begin\n{checks}\nend $check$;\n{deletes}\n"
            f"select count(*) as remaining_loadtest_users from users where {LT};\n")


def verify_sql():
    pairs = [('loadtest_users', f"select count(*) from users where {LT}")]
    pairs += [(f'orphan_{t}', f"select count(*) from {t} x where x.user_id is not null"
                              f" and not exists (select 1 from users u where u.id = x.user_id)") for t in USER_TABLES]
    pairs += [('orphan_itineraries', "select count(*) from itineraries i where not exists (select 1 from trips t where t.id = i.trip_id)"),
              ('orphan_trip_places', "select count(*) from trip_places p"
                                     " where not exists (select 1 from itineraries i where i.id = p.itinerary_id)")]
    return _rows(pairs) + ';'


def parse(out):
    rows = {}
    for line in out.splitlines():
        if '|' in line:
            k, v = line.split('|', 1)
            rows[k.strip()] = v.strip()
    return rows


def preview_verdict(rows):
    """멈출 이유 목록. 비었으면 지워도 된다."""
    reasons = []
    for k, _ in GUARDS:
        if rows.get(f'guard_{k}_ok') != '1':
            reasons.append(f'{k} 수가 기대와 다름(사용자 {EXPECTED_USERS}명, 여행 {EXPECTED_TRIPS}개여야 함)')
    for k, _ in BLOCKERS:
        if rows.get(f'block_{k}') != '0':
            reasons.append(f'{k} = {rows.get(f"block_{k}")}')
    return reasons


def verify_verdict(rows):
    expected = ['loadtest_users'] + [f'orphan_{t}' for t in USER_TABLES] + ['orphan_itineraries', 'orphan_trip_places']
    return [f'{k} = {rows.get(k)}' for k in expected if rows.get(k) != '0']


def query(env_file, sql):
    reason = check_sql(sql)
    if reason:
        raise RuntimeError(f'읽기 전용 검사 거부: {reason}')
    code, out, err = psql(env_file, ['-X', '-q', '-v', 'ON_ERROR_STOP=1', '-A', '-t', '-F', '|'], wrap(sql))
    sys.stderr.write(err)
    if code != 0:
        raise RuntimeError(f'psql 종료 코드 {code}')
    return parse(out)


def show(rows):
    for k, v in rows.items():
        print(f'{k} | {v}')


def main():
    if len(sys.argv) != 3 or sys.argv[1] not in ('preview', 'cleanup', 'verify'):
        print(__doc__, file=sys.stderr)
        return 2
    mode, env_file = sys.argv[1], sys.argv[2]
    if mode == 'verify':
        rows = query(env_file, verify_sql())
        show(rows)
        bad = verify_verdict(rows)
        print('남음: ' + ', '.join(bad) if bad else '지워짐(모두 0)')
        return 1 if bad else 0
    rows = query(env_file, preview_sql())
    show(rows)
    bad = preview_verdict(rows)
    if bad:
        print('멈춤: ' + ', '.join(bad))
        return 1
    if mode == 'preview':
        print('정리해도 됨')
        return 0
    return prod_db.run(env_file, "set statement_timeout = '60s';\n" + cleanup_sql())


if __name__ == '__main__':
    sys.exit(main())

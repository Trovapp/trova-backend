-- 시작 전 확인(읽기 전용): 남은 테스트 계정, 진행 중 작업, 사진·요약 캐시가 있는 장소 수, 오늘 외부 호출
-- 12월 15일 precheck.sql에서 테스트 계정 키 이름만 loadtest-t107로 바꿨다.
-- loadtest_users는 전체 시험 계정 수로 보여 주기만 한다. 시작 판단은 loadtest_t107_users로 한다.
select 'loadtest_users' as k, count(*)::text as v from users where provider like 'loadtest%'
union all select 'loadtest_t107_users', count(*)::text from users where provider = 'loadtest-t107'
union all select 'jobs_in_progress', count(*)::text from processing_jobs where status in ('PENDING','PROCESSING')
union all select 'drafts_in_progress', count(*)::text from trip_drafts where status in ('PENDING','PROCESSING')
union all select 'cached_place_pool', count(*)::text from places p join place_photo_searches s on s.place_id = p.id
  where p.review_summary is not null and p.phone_checked_at is not null and p.latitude is not null
    and s.status = 'FOUND' and s.checked_at > (now() at time zone 'Asia/Seoul') - interval '25 days'
    and exists (select 1 from place_photos ph where ph.place_id = p.id)
union all select 'gemini_today_pt', count(*)::text from api_call_logs where provider = 'gemini'
  and created_at >= (date_trunc('day', now() at time zone 'America/Los_Angeles') at time zone 'America/Los_Angeles') at time zone 'Asia/Seoul'
union all select 'google_places_month', count(*)::text from api_call_logs where provider = 'google-places'
  and created_at >= date_trunc('month', now() at time zone 'Asia/Seoul')
union all select 'google_nearby_month', count(*)::text from api_call_logs where provider = 'google-places'
  and operation = 'nearby-search-alternative' and created_at >= date_trunc('month', now() at time zone 'Asia/Seoul')
union all select 'place_pool_photo_any_age', count(*)::text from places p join place_photo_searches s on s.place_id = p.id
  where p.review_summary is not null and p.phone_checked_at is not null and p.latitude is not null
    and s.status = 'FOUND' and exists (select 1 from place_photos ph where ph.place_id = p.id)
union all select 'now_kst', (now() at time zone 'Asia/Seoul')::text;

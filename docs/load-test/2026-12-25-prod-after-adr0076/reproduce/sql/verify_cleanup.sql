-- cleanup 뒤 확인(읽기 전용): 테스트 계정과 그 계정에 딸린 행이 모두 0이어야 한다.
-- loadtest_users는 다른 시험 계정까지 세므로 보여 주기만 한다(판정에서 뺀다).
-- 사용자를 지우면 user_id로는 더 찾을 수 없으므로, 테스트가 남기는 이름(여행 제목 lt107-trip)으로도 본다.
select 'loadtest_users' as k, count(*)::text as v from users where provider like 'loadtest%'
union all select 'loadtest_t107_users', count(*)::text from users where provider = 'loadtest-t107'
union all select 'lt107_trips', count(*)::text from trips where title = 'lt107-trip'
union all select 'lt107_trip_places', count(*)::text from trip_places tp join itineraries i on i.id = tp.itinerary_id
  join trips t on t.id = i.trip_id where t.title = 'lt107-trip'
union all select 'orphan_trip_members', count(*)::text from trip_members m where not exists (select 1 from users u where u.id = m.user_id)
union all select 'orphan_processing_jobs', count(*)::text from processing_jobs j where j.user_id is not null and not exists (select 1 from users u where u.id = j.user_id)
union all select 'jobs_in_progress', count(*)::text from processing_jobs where status in ('PENDING','PROCESSING')
union all select 'now_kst', (now() at time zone 'Asia/Seoul')::text;

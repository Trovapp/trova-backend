\set ON_ERROR_STOP on
-- T89 시험 데이터. 합성 데이터만 쓴다(운영 덤프 없음). 표는 앱이 기동하며 만든다(ddl-auto update) — harness.py가 앱 UP 뒤에 돈다.
-- 크기는 psql 변수로 준다. psql 기본값은 T88 seed 규모(사용자 300, 장소 2만)이고, harness.py up은 기본으로 prod10x(운영 행 수 10배)를 준다.
--   users            사용자 수. 사용자 n의 여행 id = n(3일, 하루 4곳, T91 seed와 같은 모양)
--   pool             리뷰 요약·전화·사진(FOUND)이 이미 저장된 국내 장소 수. 여행 장소는 이 장소들을 돌려 쓴다(T91처럼 조회가 외부 API를 부르지 않게)
--   extra_places     그 밖의 장소 수(사진·요약 없음, 행 수 맞추기용)
--   saved_per_user   사용자마다 저장 장소 수(완료된 분석 작업 1개에 딸림)
--   bookmarks_per_user 사용자마다 북마크 수(폴더 1개)
--   extra_trips      행 수 맞추기용 여행 수(2일, 하루 4곳, 사용자에게 돌려 배정). 시험이 직접 부르지 않는다
--   extra_jobs       행 수 맞추기용 끝난 분석 작업 수(저장 장소 없음)
-- 몰림(S2)용 여행: id = users + 1, 주인은 사용자 1, 나머지 모든 사용자가 EDITOR. 장소는 pool 첫 4곳.
-- 프리셋 값(t88, prod10x)은 harness.py PRESETS에 있다.
\if :{?users}
\else
\set users 300
\endif
\if :{?pool}
\else
\set pool 40
\endif
\if :{?extra_places}
\else
\set extra_places 20000
\endif
\if :{?saved_per_user}
\else
\set saved_per_user 10
\endif
\if :{?bookmarks_per_user}
\else
\set bookmarks_per_user 5
\endif
\if :{?extra_trips}
\else
\set extra_trips 0
\endif
\if :{?extra_jobs}
\else
\set extra_jobs 0
\endif

BEGIN;
DO $check$ BEGIN
  IF EXISTS (SELECT 1 FROM users) THEN RAISE EXCEPTION 'users not empty: seed only once per fresh DB'; END IF;
END $check$;

INSERT INTO users(id, provider, provider_user_id, nickname, created_at)
SELECT n, 'loadtest-t89', 't89-' || n, 't89-' || n, now() FROM generate_series(1, :users) n;

-- 장소: 1..pool은 캐시가 찬 국내 장소, 그 뒤는 행 수용.
INSERT INTO places(id, google_place_id, name, category, latitude, longitude, address, rating, user_rating_count,
                   last_synced_at, review_summary, review_summary_generated_at, phone, phone_checked_at)
SELECT n, 't89-pool-' || n, '합성 캐시 장소 ' || n, 'tourist_attraction',
       37.50 + (n % 20) * 0.004, 126.95 + (n / 20) * 0.006, '서울 종로구 합성로 ' || n, 4.3, 120 + n, now(),
       '{"highlights":"합성 요약 ' || n || '","pros":["넓다","조용하다"],"cons":["주차가 어렵다"],"hours":"09:00~18:00","fee":"무료","tips":["오전 방문"],"checklist":["편한 신발"]}',
       now(), '02-000-' || lpad(n::text, 4, '0'), now()
FROM generate_series(1, :pool) n;
-- snippet_order는 @OrderColumn이라 NOT NULL, 0부터 센다.
INSERT INTO place_review_snippets(place_id, snippet_order, snippet)
SELECT n, k - 1, '합성 리뷰 ' || n || '-' || k FROM generate_series(1, :pool) n CROSS JOIN generate_series(1, 3) k;
INSERT INTO place_photo_searches(place_id, status, checked_at, search_query, note)
SELECT n, 'FOUND', now(), '합성 캐시 장소 ' || n, 't89 seed' FROM generate_series(1, :pool) n;
INSERT INTO place_photos(place_id, source, url, width, height, link_url, site_name, position, fetched_at)
SELECT n, 'kakao', 'https://img.fakecdn.test/i/t89-' || n || '-' || k || '.png', 1200, 900,
       'https://blog.fakeblog.test/p/t89/' || n, '합성블로그', k, now()
FROM generate_series(1, :pool) n CROSS JOIN generate_series(0, 4) k;
INSERT INTO places(id, google_place_id, name, category, latitude, longitude, address, last_synced_at)
SELECT :pool + n, 't89-extra-' || n, '합성 장소 ' || n, 'restaurant',
       33.2 + (n % 400) * 0.01, 126.2 + (n / 400) * 0.01, '합성시 합성구 ' || n, now()
FROM generate_series(1, :extra_places) n;

-- 여행: 사용자 n의 여행 id n(30일 뒤 3일). 날짜를 미래 30일로 두어 날씨 스케줄러(오늘~5일 뒤만 봄)가 Gemini를 부르지 않게.
INSERT INTO trips(id, user_id, title, start_date, end_date, created_at, updated_at, version)
SELECT n, n, 't89 여행 ' || n, current_date + 30, current_date + 32, now(), now(), 0 FROM generate_series(1, :users) n;
INSERT INTO trips(id, user_id, title, start_date, end_date, created_at, updated_at, version)
VALUES (:users + 1, 1, 't89 몰림 여행', current_date + 30, current_date + 30, now(), now(), 0);
INSERT INTO trip_members(trip_id, user_id, role, joined_at)
SELECT n, n, 'OWNER', now() FROM generate_series(1, :users) n;
INSERT INTO trip_members(trip_id, user_id, role, joined_at)
SELECT :users + 1, n, CASE WHEN n = 1 THEN 'OWNER' ELSE 'EDITOR' END, now() FROM generate_series(1, :users) n;
INSERT INTO itineraries(id, trip_id, day_number, date)
SELECT (n - 1) * 3 + d, n, d, current_date + 30 + (d - 1) FROM generate_series(1, :users) n CROSS JOIN generate_series(1, 3) d;
INSERT INTO itineraries(id, trip_id, day_number, date) VALUES (:users * 3 + 1, :users + 1, 1, current_date + 30);
INSERT INTO trip_places(id, itinerary_id, place_name, region, category, latitude, longitude, visit_order, source,
                        google_place_id, visit_start_time, visit_end_time, created_at, version)
SELECT ((n - 1) * 3 + (d - 1)) * 4 + s, (n - 1) * 3 + d, p.name, '서울', p.category, p.latitude, p.longitude, s - 1, 'NORMAL',
       p.google_place_id, '09:00'::time + (s - 1) * interval '2 hours', '10:00'::time + (s - 1) * interval '2 hours', now(), 0
FROM generate_series(1, :users) n CROSS JOIN generate_series(1, 3) d CROSS JOIN generate_series(1, 4) s
JOIN places p ON p.id = 1 + ((n * 12 + (d - 1) * 4 + s) % :pool);
INSERT INTO trip_places(id, itinerary_id, place_name, region, category, latitude, longitude, visit_order, source,
                        google_place_id, visit_start_time, visit_end_time, created_at, version)
SELECT :users * 12 + s, :users * 3 + 1, p.name, '서울', p.category, p.latitude, p.longitude, s - 1, 'NORMAL', p.google_place_id,
       '09:00'::time + (s - 1) * interval '2 hours', '10:00'::time + (s - 1) * interval '2 hours', now(), 0
FROM generate_series(1, 4) s JOIN places p ON p.id = s;

-- 행 수 맞추기용 여행: id users+1+i, 주인 사용자 1 + (i-1) % users, 40일 뒤 2일. 일정 id·장소 id는 몰림 여행 뒤에 이어 붙인다.
INSERT INTO trips(id, user_id, title, start_date, end_date, created_at, updated_at, version)
SELECT :users + 1 + i, 1 + (i - 1) % :users, 't89 추가 여행 ' || i, current_date + 40, current_date + 41, now(), now(), 0
FROM generate_series(1, :extra_trips) i;
INSERT INTO trip_members(trip_id, user_id, role, joined_at)
SELECT :users + 1 + i, 1 + (i - 1) % :users, 'OWNER', now() FROM generate_series(1, :extra_trips) i;
INSERT INTO itineraries(id, trip_id, day_number, date)
SELECT :users * 3 + 1 + (i - 1) * 2 + d, :users + 1 + i, d, current_date + 40 + (d - 1)
FROM generate_series(1, :extra_trips) i CROSS JOIN generate_series(1, 2) d;
INSERT INTO trip_places(id, itinerary_id, place_name, region, category, latitude, longitude, visit_order, source,
                        google_place_id, visit_start_time, visit_end_time, created_at, version)
SELECT :users * 12 + 4 + ((i - 1) * 2 + (d - 1)) * 4 + s, :users * 3 + 1 + (i - 1) * 2 + d, p.name, '서울', p.category,
       p.latitude, p.longitude, s - 1, 'NORMAL', p.google_place_id,
       '09:00'::time + (s - 1) * interval '2 hours', '10:00'::time + (s - 1) * interval '2 hours', now(), 0
FROM generate_series(1, :extra_trips) i CROSS JOIN generate_series(1, 2) d CROSS JOIN generate_series(1, 4) s
JOIN places p ON p.id = 1 + ((i * 8 + (d - 1) * 4 + s) % :pool);

-- 저장 장소: 사용자마다 완료된 분석 작업 1개 + 저장 장소 saved_per_user개(장소 목록 /api/places 크기).
INSERT INTO processing_jobs(id, user_id, source_url, title, source_platform, status, retry_count, created_at, updated_at)
SELECT n, n, 'https://www.youtube.com/shorts/t89seed' || n, 't89 합성 영상 ' || n, 'YOUTUBE', 'DONE', 0,
       now() - interval '10 days', now() - interval '10 days'
FROM generate_series(1, :users) n;
INSERT INTO processing_jobs(id, user_id, source_url, title, source_platform, status, retry_count, created_at, updated_at)
SELECT :users + i, 1 + (i - 1) % :users, 'https://www.youtube.com/shorts/t89old' || i, 't89 지난 영상 ' || i, 'YOUTUBE', 'DONE', 0,
       now() - interval '20 days', now() - interval '20 days'
FROM generate_series(1, :extra_jobs) i;
INSERT INTO saved_places(processing_job_id, user_id, place_name, region, category, latitude, longitude, source_url, title,
                         source_platform, address, created_at)
SELECT n, n, p.name, '서울', p.category, p.latitude, p.longitude, 'https://www.youtube.com/shorts/t89seed' || n,
       't89 합성 영상 ' || n, 'YOUTUBE', p.address, now() - interval '10 days' + k * interval '1 minute'
FROM generate_series(1, :users) n CROSS JOIN generate_series(1, :saved_per_user) k
JOIN places p ON p.id = 1 + ((n + k) % :pool);

-- 북마크: 사용자마다 폴더 1개 + 북마크 bookmarks_per_user개(서로 다른 장소).
INSERT INTO bookmark_folders(id, user_id, name, color, created_at)
SELECT n, n, 't89 폴더', '#3B82F6', now() FROM generate_series(1, :users) n;
INSERT INTO bookmarks(user_id, place_id, folder_id, created_at)
SELECT n, 1 + ((n * 7 + k) % (:pool + :extra_places)), n, now()
FROM generate_series(1, :users) n CROSS JOIN generate_series(1, :bookmarks_per_user) k;

-- id를 직접 넣은 표는 시퀀스를 맞춘다(앱이 새 행을 넣을 때 겹치지 않게).
SELECT setval(pg_get_serial_sequence('users', 'id'), (SELECT max(id) FROM users));
SELECT setval(pg_get_serial_sequence('places', 'id'), (SELECT max(id) FROM places));
SELECT setval(pg_get_serial_sequence('trips', 'id'), (SELECT max(id) FROM trips));
SELECT setval(pg_get_serial_sequence('itineraries', 'id'), (SELECT max(id) FROM itineraries));
SELECT setval(pg_get_serial_sequence('trip_places', 'id'), (SELECT max(id) FROM trip_places));
SELECT setval(pg_get_serial_sequence('processing_jobs', 'id'), (SELECT max(id) FROM processing_jobs));
SELECT setval(pg_get_serial_sequence('bookmark_folders', 'id'), (SELECT max(id) FROM bookmark_folders));
COMMIT;
ANALYZE;
SELECT 'users' AS t, count(*) FROM users UNION ALL SELECT 'places', count(*) FROM places
UNION ALL SELECT 'place_photos', count(*) FROM place_photos UNION ALL SELECT 'trips', count(*) FROM trips
UNION ALL SELECT 'trip_members', count(*) FROM trip_members UNION ALL SELECT 'itineraries', count(*) FROM itineraries
UNION ALL SELECT 'trip_places', count(*) FROM trip_places UNION ALL SELECT 'processing_jobs', count(*) FROM processing_jobs
UNION ALL SELECT 'saved_places', count(*) FROM saved_places UNION ALL SELECT 'bookmarks', count(*) FROM bookmarks
UNION ALL SELECT 'bookmark_folders', count(*) FROM bookmark_folders;
-- 몰림 시험이 쓸 값(harness.py가 meta.json에 남긴다).
SELECT 'crowd_trip_id' AS k, (:users + 1)::text AS v
UNION ALL SELECT 'crowd_trip_place_id', min(id)::text FROM trip_places WHERE itinerary_id = :users * 3 + 1;
-- pg_stat_statements는 seed 쿼리를 빼고 시작하도록 비운다.
SELECT pg_stat_statements_reset();

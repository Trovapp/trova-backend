\set ON_ERROR_STOP on
-- 합성 데이터만 쓴다(운영 덤프 없음). 2026-11-25 seed와 같은 사용자·여행 구조 + 사진 조회용 국내 장소 20,000곳.
CREATE EXTENSION IF NOT EXISTS vector;
ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768);
INSERT INTO users(id,provider,provider_user_id,nickname,created_at)
SELECT n,'google','isolated-memdiet-587-'||n,'메모리측정'||n,now() FROM generate_series(1,300)n;
INSERT INTO trips(id,user_id,title,start_date,end_date,created_at,updated_at,version)
SELECT n,n,'격리 측정 여행 '||n,'2026-12-02','2026-12-02',now(),now(),0 FROM generate_series(1,300)n;
INSERT INTO trip_members(trip_id,user_id,role,joined_at)
SELECT n,n,'OWNER',now() FROM generate_series(1,300)n;
INSERT INTO itineraries(id,trip_id,day_number,date)
SELECT n,n,1,'2026-12-02' FROM generate_series(1,300)n;
INSERT INTO trip_places(id,itinerary_id,place_name,region,category,latitude,longitude,visit_order,source,visit_start_time,visit_end_time,created_at,version)
SELECT (n-1)*4+p,n,'격리 합성 장소 '||p,'서울','tourist_attraction',37.5759+p*0.001,126.9768+p*0.001,p,'NORMAL',
('09:00'::time+(p-1)*interval '2 hours'),('10:00'::time+(p-1)*interval '2 hours'),now(),0
FROM generate_series(1,300)n CROSS JOIN generate_series(1,4)p;
-- 사진 API(/api/places/{id}/photos)용 국내 장소. 주소가 '서울'로 시작해 카카오 이미지 검색 + 이미지 받기·축소 + Gemini 고르기 경로를 탄다.
INSERT INTO places(id,google_place_id,name,category,latitude,longitude,address,last_synced_at)
SELECT n,'isolated-587-'||n,'합성 사진 장소 '||n,'tourist_attraction',37.55+(n%100)*0.001,126.97+(n/100)*0.0005,
'서울 종로구 세종대로 '||n,now() FROM generate_series(1,20000)n;
SELECT setval(pg_get_serial_sequence('users','id'),300);
SELECT setval(pg_get_serial_sequence('trips','id'),300);
SELECT setval(pg_get_serial_sequence('itineraries','id'),300);
SELECT setval(pg_get_serial_sequence('trip_places','id'),1200);
SELECT setval(pg_get_serial_sequence('places','id'),20000);
ANALYZE;
SELECT 'users',count(*) FROM users UNION ALL SELECT 'trips',count(*) FROM trips
UNION ALL SELECT 'trip_places',count(*) FROM trip_places UNION ALL SELECT 'places',count(*) FROM places;

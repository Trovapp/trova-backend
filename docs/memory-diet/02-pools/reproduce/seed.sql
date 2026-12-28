\set ON_ERROR_STOP on
-- 3단계(T56)는 1단계 파일을 내용 그대로 복사해 쓴다(이름의 t55도 그대로).
-- 1단계(T55) 합성 데이터. 0단계 seed(사용자 300·여행 300·사진용 장소 20,000)를 바탕으로, 사용자마다 여행 모양을 다르게 했다
-- (사용자 흐름 부하 — 같은 여행 하나를 모두가 보는 대신, 일수 1~3일·하루 장소 3~6곳, 장소 이름도 모두 달라 사진 캐시가 장소마다 따로 찬다).
-- 운영 덤프 없음.
CREATE EXTENSION IF NOT EXISTS vector;
ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768);
INSERT INTO users(id,provider,provider_user_id,nickname,created_at)
SELECT n,'google','isolated-memdiet-t55-'||n,'메모리측정'||n,now() FROM generate_series(1,300)n;
-- 일수 = 1 + n % 3
INSERT INTO trips(id,user_id,title,start_date,end_date,created_at,updated_at,version)
SELECT n,n,'격리 측정 여행 '||n,'2026-12-10'::date,'2026-12-10'::date + (n % 3),now(),now(),0 FROM generate_series(1,300)n;
INSERT INTO trip_members(trip_id,user_id,role,joined_at)
SELECT n,n,'OWNER',now() FROM generate_series(1,300)n;
INSERT INTO itineraries(id,trip_id,day_number,date)
SELECT (n-1)*3+d,n,d,'2026-12-10'::date + (d-1)
FROM generate_series(1,300)n CROSS JOIN generate_series(1,3)d WHERE d <= 1 + n % 3;
-- 하루 장소 수 = 3 + (n + d) % 4 (3~6곳). 이름이 장소마다 달라 사진 경로(카카오 이미지 검색 → 이미지 받기·축소 → Gemini)가 장소마다 한 번씩 돈다.
-- google_place_id로 아래 places 한 곳(id = 여행 장소 id)과 연결한다. 연결이 없으면 앱의 여행 장소 사진(/api/trip-places/{id}/photos)이
-- 빈 목록으로 바로 끝나 무거운 경로를 타지 않는다(PlacePhotoController.tripPlacePhotos → TripService.findLinkedTripPlace).
INSERT INTO trip_places(id,itinerary_id,place_name,region,category,latitude,longitude,visit_order,source,visit_start_time,visit_end_time,created_at,version,google_place_id)
SELECT ((n-1)*3+(d-1))*6+p,(n-1)*3+d,'합성 장소 '||n||'-'||d||'-'||p,'서울','tourist_attraction',
37.55+(n%50)*0.002+p*0.001,126.95+(n/50)*0.004+d*0.001,p,'NORMAL',
('09:00'::time+(p-1)*interval '2 hours'),('10:00'::time+(p-1)*interval '2 hours'),now(),0,'isolated-t55-'||(((n-1)*3+(d-1))*6+p)
FROM generate_series(1,300)n CROSS JOIN generate_series(1,3)d CROSS JOIN generate_series(1,6)p
WHERE d <= 1 + n % 3 AND p <= 3 + (n + d) % 4;
-- 사진 API(/api/places/{id}/photos)용 국내 장소(0단계와 같음).
INSERT INTO places(id,google_place_id,name,category,latitude,longitude,address,last_synced_at)
SELECT n,'isolated-t55-'||n,'합성 사진 장소 '||n,'tourist_attraction',37.55+(n%100)*0.001,126.97+(n/100)*0.0005,
'서울 종로구 세종대로 '||n,now() FROM generate_series(1,20000)n;
SELECT setval(pg_get_serial_sequence('users','id'),300);
SELECT setval(pg_get_serial_sequence('trips','id'),300);
SELECT setval(pg_get_serial_sequence('itineraries','id'),900);
SELECT setval(pg_get_serial_sequence('trip_places','id'),5400);
SELECT setval(pg_get_serial_sequence('places','id'),20000);
ANALYZE;
SELECT 'users',count(*) FROM users UNION ALL SELECT 'trips',count(*) FROM trips UNION ALL SELECT 'itineraries',count(*) FROM itineraries
UNION ALL SELECT 'trip_places',count(*) FROM trip_places UNION ALL SELECT 'places',count(*) FROM places;

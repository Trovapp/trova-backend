\set ON_ERROR_STOP on
-- 4단계(T59) 추가 합성 데이터. 3단계 seed.sql(사용자 300·여행 300·사진용 장소 20,000)을 먼저 넣은 뒤에 넣는다. 운영 덤프 없음.
-- 같은 여행에 몰리는 경우(여행 상세·사진·공동 편집)를 위해 사용자 2~100을 여행 1(주인 사용자 1)의 편집 멤버로 넣는다.
-- 여행 1: 2일, day1 장소 id 1~5, day2 장소 id 7~12(3단계 seed의 계산식 그대로).
-- 사진 몰림은 예열이 건드리지 않는 day2 장소를 쓴다: 캐시 없음 7~10(N마다 새 장소), 캐시 있음 11(1 CPU 동안 한 번 미리 채움).
INSERT INTO trip_members(trip_id,user_id,role,joined_at)
SELECT 1,n,'EDITOR',now() FROM generate_series(2,100)n;
SELECT 'trip1_members',count(*) FROM trip_members WHERE trip_id=1;
SELECT 'trip1_places',string_agg(tp.id::text,',' ORDER BY tp.id) FROM trip_places tp JOIN itineraries i ON i.id=tp.itinerary_id WHERE i.trip_id=1;

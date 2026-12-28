\set ON_ERROR_STOP on
-- 7단계(T83) 복제 데이터. 1·3단계 seed(../../03-heavy-limits/reproduce/seed.sql)의 사용자·여행 모양을 그대로 쓰고 두 곳을 바꿨다.
-- 1) 여행 장소에 google_place_id를 넣지 않는다 — 조회 사용자가 사진·상세 경로로 실제 외부 API를 부르지 않게(조회는 DB만).
-- 2) 사진 새 검색은 실제 국내 장소 40곳(places id 1~40)으로만 한다(/api/places/{id}/photos → 실제 카카오 이미지 검색 + Gemini 1회).
--    이름·주소는 공개 관광지, 좌표는 대략값(사진 검색은 이름·주소로 검색어를 만든다). 국내라 Google 경로를 타지 않는다.
-- 3) 여행·일차 날짜는 오늘 60일 전(과거)이다. 날씨 스케줄러(WeatherCheckScheduler, 한국 8·12·16·20시)는 오늘~5일 뒤 일차만
--    보는데, 예전 고정 날짜(2026-12-10~12)는 실험 날짜와 겹쳐 ABBA 1차 r1(11:58 시작)에서 12시 정각에 일차 100개의 장소 태깅이
--    Gemini를 불렀고, 관문의 단계 몫을 먼저 써서 영상 분석 2개가 403으로 실패했다(README "ABBA 1차 결과와 원인").
-- 사용자: 1~100 조회, 201~300 영상 분석 접수(사용자마다 다른 영상 — 같은 영상 합류·재사용(ADR 0067)이 섞이지 않게). 운영 덤프 없음.
CREATE EXTENSION IF NOT EXISTS vector;
ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768);
INSERT INTO users(id,provider,provider_user_id,nickname,created_at)
SELECT n,'google','isolated-memdiet-t83-'||n,'메모리측정'||n,now() FROM generate_series(1,300)n;
INSERT INTO trips(id,user_id,title,start_date,end_date,created_at,updated_at,version)
SELECT n,n,'격리 측정 여행 '||n,current_date - 60,current_date - 60 + (n % 3),now(),now(),0 FROM generate_series(1,300)n;
INSERT INTO trip_members(trip_id,user_id,role,joined_at)
SELECT n,n,'OWNER',now() FROM generate_series(1,300)n;
INSERT INTO itineraries(id,trip_id,day_number,date)
SELECT (n-1)*3+d,n,d,current_date - 60 + (d-1)
FROM generate_series(1,300)n CROSS JOIN generate_series(1,3)d WHERE d <= 1 + n % 3;
INSERT INTO trip_places(id,itinerary_id,place_name,region,category,latitude,longitude,visit_order,source,visit_start_time,visit_end_time,created_at,version)
SELECT ((n-1)*3+(d-1))*6+p,(n-1)*3+d,'합성 장소 '||n||'-'||d||'-'||p,'서울','tourist_attraction',
37.55+(n%50)*0.002+p*0.001,126.95+(n/50)*0.004+d*0.001,p,'NORMAL',
('09:00'::time+(p-1)*interval '2 hours'),('10:00'::time+(p-1)*interval '2 hours'),now(),0
FROM generate_series(1,300)n CROSS JOIN generate_series(1,3)d CROSS JOIN generate_series(1,6)p
WHERE d <= 1 + n % 3 AND p <= 3 + (n + d) % 4;
INSERT INTO places(id,google_place_id,name,category,latitude,longitude,address,last_synced_at) VALUES
(1,'t83-real-1','경복궁','tourist_attraction',37.5796,126.9770,'서울 종로구 사직로 161',now()),
(2,'t83-real-2','N서울타워','tourist_attraction',37.5512,126.9882,'서울 용산구 남산공원길 105',now()),
(3,'t83-real-3','창덕궁','tourist_attraction',37.5794,126.9910,'서울 종로구 율곡로 99',now()),
(4,'t83-real-4','북촌한옥마을','tourist_attraction',37.5826,126.9830,'서울 종로구 계동길 37',now()),
(5,'t83-real-5','롯데월드타워','tourist_attraction',37.5126,127.1026,'서울 송파구 올림픽로 300',now()),
(6,'t83-real-6','동대문디자인플라자','tourist_attraction',37.5665,127.0092,'서울 중구 을지로 281',now()),
(7,'t83-real-7','국립중앙박물관','museum',37.5240,126.9803,'서울 용산구 서빙고로 137',now()),
(8,'t83-real-8','광장시장','market',37.5700,126.9996,'서울 종로구 창경궁로 88',now()),
(9,'t83-real-9','서울숲','park',37.5444,127.0374,'서울 성동구 뚝섬로 273',now()),
(10,'t83-real-10','익선동 한옥거리','tourist_attraction',37.5743,126.9898,'서울 종로구 익선동',now()),
(11,'t83-real-11','해운대해수욕장','tourist_attraction',35.1587,129.1604,'부산 해운대구 우동',now()),
(12,'t83-real-12','광안리해수욕장','tourist_attraction',35.1532,129.1186,'부산 수영구 광안해변로 219',now()),
(13,'t83-real-13','감천문화마을','tourist_attraction',35.0975,129.0106,'부산 사하구 감내2로 203',now()),
(14,'t83-real-14','해동용궁사','tourist_attraction',35.1883,129.2233,'부산 기장군 기장읍 용궁길 86',now()),
(15,'t83-real-15','자갈치시장','market',35.0966,129.0306,'부산 중구 자갈치해안로 52',now()),
(16,'t83-real-16','흰여울문화마을','tourist_attraction',35.0784,129.0444,'부산 영도구 영선동4가',now()),
(17,'t83-real-17','성산일출봉','tourist_attraction',33.4581,126.9425,'제주 서귀포시 성산읍 일출로 284-12',now()),
(18,'t83-real-18','협재해수욕장','tourist_attraction',33.3940,126.2397,'제주 제주시 한림읍 협재리',now()),
(19,'t83-real-19','천지연폭포','tourist_attraction',33.2463,126.5544,'제주 서귀포시 남성중로 2-15',now()),
(20,'t83-real-20','오설록 티뮤지엄','museum',33.3060,126.2895,'제주 서귀포시 안덕면 신화역사로 15',now()),
(21,'t83-real-21','우도','tourist_attraction',33.5000,126.9530,'제주 제주시 우도면',now()),
(22,'t83-real-22','전주한옥마을','tourist_attraction',35.8150,127.1530,'전북 전주시 완산구 기린대로 99',now()),
(23,'t83-real-23','경기전','tourist_attraction',35.8153,127.1497,'전북 전주시 완산구 태조로 44',now()),
(24,'t83-real-24','불국사','tourist_attraction',35.7900,129.3320,'경북 경주시 불국로 385',now()),
(25,'t83-real-25','동궁과 월지','tourist_attraction',35.8347,129.2266,'경북 경주시 원화로 102',now()),
(26,'t83-real-26','첨성대','tourist_attraction',35.8347,129.2190,'경북 경주시 인왕동 839-1',now()),
(27,'t83-real-27','황리단길','tourist_attraction',35.8381,129.2100,'경북 경주시 포석로 1080',now()),
(28,'t83-real-28','안목해변 커피거리','tourist_attraction',37.7719,128.9470,'강원 강릉시 창해로14번길',now()),
(29,'t83-real-29','경포해변','tourist_attraction',37.8055,128.9080,'강원 강릉시 창해로 514',now()),
(30,'t83-real-30','오죽헌','tourist_attraction',37.7795,128.8785,'강원 강릉시 율곡로3139번길 24',now()),
(31,'t83-real-31','남이섬','tourist_attraction',37.7900,127.5258,'강원 춘천시 남산면 남이섬길 1',now()),
(32,'t83-real-32','오동도','tourist_attraction',34.7445,127.7668,'전남 여수시 오동도로 222',now()),
(33,'t83-real-33','순천만국가정원','park',34.9300,127.4985,'전남 순천시 국가정원1호길 47',now()),
(34,'t83-real-34','순천만습지','park',34.8870,127.5100,'전남 순천시 순천만길 513-25',now()),
(35,'t83-real-35','안동하회마을','tourist_attraction',36.5390,128.5180,'경북 안동시 풍천면 전서로 186',now()),
(36,'t83-real-36','성심당 본점','bakery',36.3276,127.4273,'대전 중구 대종로480번길 15',now()),
(37,'t83-real-37','수원화성','tourist_attraction',37.2850,127.0190,'경기 수원시 팔달구 정조로 825',now()),
(38,'t83-real-38','김광석다시그리기길','tourist_attraction',35.8600,128.6070,'대구 중구 달구벌대로 2238',now()),
(39,'t83-real-39','죽녹원','park',35.3270,126.9860,'전남 담양군 담양읍 죽녹원로 119',now()),
(40,'t83-real-40','대릉원','tourist_attraction',35.8380,129.2120,'경북 경주시 황남동 31-1',now());
SELECT setval(pg_get_serial_sequence('users','id'),300);
SELECT setval(pg_get_serial_sequence('trips','id'),300);
SELECT setval(pg_get_serial_sequence('itineraries','id'),900);
SELECT setval(pg_get_serial_sequence('trip_places','id'),5400);
SELECT setval(pg_get_serial_sequence('places','id'),1000);
ANALYZE;
SELECT 'users',count(*) FROM users UNION ALL SELECT 'trips',count(*) FROM trips UNION ALL SELECT 'itineraries',count(*) FROM itineraries
UNION ALL SELECT 'trip_places',count(*) FROM trip_places UNION ALL SELECT 'places',count(*) FROM places;

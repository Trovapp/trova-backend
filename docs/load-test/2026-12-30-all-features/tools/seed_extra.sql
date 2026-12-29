-- 모든 기능 부하 시험(#700) 덧붙임 seed. T89 seed.sql(prod10x) 뒤에 server_all.py up이 한 번 넣는다. 합성 데이터만.
-- 알림: 사용자마다 비 알림 5개(첫날 일정·첫 장소). 알림 목록과 알림 닫기(dismiss)가 빈 목록이 아니게.
BEGIN;
-- 장소 임베딩 열: 운영 DB에는 있고(개인화 RAG) 앱 ddl-auto는 만들지 않는다. T88 seed는 넣었고 T89 seed.sql에는 빠져 있어
-- 여행에 장소를 넣는 쓰기가 500이 됐다(같은 트랜잭션 안 임베딩 조회 실패, 2026-12-29 확인). README '전부터 있던 문제'.
CREATE EXTENSION IF NOT EXISTS vector;
ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768);
-- 운영은 장소 대부분에 임베딩이 있다. 지어낸 값(id로 정한 768개 수)을 넣고, 가장 큰 id 2,000곳만 비워 둔다
-- (관리자 임베딩 다시 채우기가 할 일이 있게. 2,000은 추정, README 3절).
UPDATE places p SET embedding = (SELECT array_agg(sin(p.id * 0.37 + g * 0.011))::vector(768) FROM generate_series(1, 768) g)
 WHERE p.embedding IS NULL AND p.id <= (SELECT max(id) - 2000 FROM places);
CREATE INDEX IF NOT EXISTS places_embedding_idx ON places USING ivfflat (embedding vector_cosine_ops);
-- 찜 기능 사용자 블록(491~520): 저장 장소 절반(id 짝수)에 풀 장소의 구글 ID를 이어 둔다. 운영은 분석이 구글 ID를 채운다.
-- 가짜 글 검색은 저장 장소 좌표를 모르므로, 이어 둔 쪽(바로 연결)과 안 이은 쪽(검색 후 맞추기, 이름·좌표가 안 맞아 422) 둘 다 지나게.
UPDATE saved_places SET google_place_id = 't89-pool-' || (1 + id % 60)
 WHERE user_id BETWEEN 491 AND 520 AND id % 2 = 0 AND (google_place_id IS NULL OR google_place_id = '');
INSERT INTO notifications(user_id, itinerary_id, title, body, precipitation_prob, trip_place_id, is_read, created_at)
SELECT n, (n - 1) * 3 + 1, 't700 비 소식', '합성 알림 ' || k, 0.7, ((n - 1) * 3) * 4 + 1, false, now() - k * interval '1 hour'
FROM generate_series(1, 750) n CROSS JOIN generate_series(1, 5) k;
COMMIT;
ANALYZE notifications;
ANALYZE places;
SELECT 'places_without_embedding', count(*) FROM places WHERE embedding IS NULL;
SELECT 'notifications', count(*) FROM notifications;
SELECT pg_stat_statements_reset();

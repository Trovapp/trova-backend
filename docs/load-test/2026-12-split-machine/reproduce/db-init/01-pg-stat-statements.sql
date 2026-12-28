-- 처음 DB를 만들 때 한 번 돈다. 쿼리별 시간(PRD 6절)을 보려고 확장을 켠다. 운영 Supabase에도 같은 확장이 기본으로 있다.
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
CREATE EXTENSION IF NOT EXISTS vector;

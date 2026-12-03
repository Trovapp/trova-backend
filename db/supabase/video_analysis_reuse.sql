-- #601 (ADR 0067): 다른 사용자가 같은 영상을 공유하면 AI 분석을 한 번만.
-- 이 레포는 Flyway 대신 Hibernate ddl-auto:update를 쓴다(ADR 0055와 같은 방식). 배포 때 엔티티 매핑으로 만들어지는
-- 표·nullable 컬럼과 같은 DDL이며, 명시 적용이 필요한 환경을 위한 참고다. 기존 데이터 backfill은 없다.
-- 이 작업에서는 개발/운영 DB에 실행하지 않았다. 운영 DB 반영은 배포 때 승인을 받는다.

-- 영상에서 뽑은 공개 정보(장소·지오코딩·제목)만 담는다. 사용자와 연결하는 컬럼이 없다.
CREATE TABLE IF NOT EXISTS public.video_analysis_results (
    id            bigserial PRIMARY KEY,
    video_key     varchar(200)                NOT NULL,
    source_job_id bigint                      NOT NULL,
    title         varchar(255),
    result_json   text                        NOT NULL,
    created_at    timestamp without time zone NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_video_analysis_results_key_created
    ON public.video_analysis_results (video_key, created_at);
-- ADR 0048: 새 public 표는 ensure_rls 트리거가 RLS를 켠다. 트리거가 없는 환경이면 직접 켠다.
ALTER TABLE public.video_analysis_results ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.processing_jobs ADD COLUMN IF NOT EXISTS reused_from_job_id bigint;
ALTER TABLE public.processing_jobs ADD COLUMN IF NOT EXISTS fresh_analysis_requested boolean;

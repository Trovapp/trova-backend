-- T98 예약 연결: 여행 장소의 "예약했어요" 표시. 이 레포는 Flyway 대신 Hibernate ddl-auto:update를 쓴다(ADR 0055와 같은 방식).
-- 배포 시 엔티티 매핑(TripPlace.bookedAt, bookedByUserId)으로 추가되는 nullable 컬럼과 같은 DDL이며, 명시 적용이 필요한 환경을 위한 참고다.
-- 기존 행은 null(미예약)로 남는다. backfill·인덱스는 없다. booked_by_user_id는 역참조라 FK를 걸지 않는다(탈퇴해도 표시만 남음).
-- 이 작업에서는 개발/운영 DB에 실행하지 않았다.
ALTER TABLE public.trip_places ADD COLUMN IF NOT EXISTS booked_at timestamp without time zone;
ALTER TABLE public.trip_places ADD COLUMN IF NOT EXISTS booked_by_user_id bigint;

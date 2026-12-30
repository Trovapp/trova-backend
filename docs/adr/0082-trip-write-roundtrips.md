# ADR 0082: 여행 쓰기의 DB 왕복 줄이기

- 상태: 제안
- 날짜: 2026-12-30
- 관련: #714, [0053 공동 편집](0053-trip-edit-members.md), [0070 입장 8칸](0070-api-admission-limit.md), [0076 트랜잭션 없는 읽기](0076-read-without-transaction.md), [부하 시험 6.10](../load-test/2026-12-30-all-features/README.md)

## 배경

전 기능 부하 시험(6.10)에서 여행 고치기와 여행 장소 고치기만 초당 4회 레시피에서 입장 8칸을 넘겼다.
요청 하나가 DB 왕복 수 × 약 31ms만큼 칸을 잡는데, 여행 쪽 쓰기는 요청당 왕복이 4~19번이었다.
그 값은 운영 지표 `trova.db.queries.per.request`로 셌다. 이 지표는 Hibernate 문장만 세고 변경 기록의
`JdbcTemplate` 문장 2개와 COMMIT은 세지 않으므로 실제 왕복은 더 많다.

## 고치기 전 왕복 수

`TripWriteRoundTripTest`로 셌다. 요청 스레드가 실행한 문장마다 1, COMMIT마다 1이다(배치는 1). pgjdbc는 BEGIN을
첫 문장에 붙여 보내므로 따로 세지 않는다. 여행은 3일 × 하루 4곳, 멤버 2명이고 친구가 고친다(삭제만 주인).
장소 추가·끼워 넣기·교체에는 운영에서 임베딩 확인 조회 1번이 더 드는데, 이 시험 밖이라 표에 넣지 않았다.
`활동 기록`은 `insert into trip_activity` 다음 `delete ... offset 100 rows`(최근 100개만 남기기) 두 문장이다.

| API | 왕복 | 차례 |
|---|---:|---|
| `DELETE /api/trips/{id}` | 32 | 사용자 · `trips for update`(id) · `trips for update`(행) · 주인 사용자 · 일차 목록 · 일차마다 [알림 목록 · 장소 목록 · 장소 4곳 delete] × 3 · 재구성 목록 · 공유 링크 목록 · 멤버 목록 · `delete trip_members` · 남은 장소 4곳 delete · 일차 3개 delete · `delete trips` · COMMIT |
| `PATCH /api/trips/{id}/dates` | 16 | 사용자 · `trips for no key update` · 주인 사용자 · 멤버 목록 · 일차 목록 · 활동 기록 2 · `update trips` · 일차 3개 update · 알림 목록 · COMMIT · (응답) 장소 목록 · 일차 목록 · 여행 |
| `POST /api/trips/{tripId}/days/{day}/places` | 12 | 사용자 · 여행+멤버 · 일차 · 카탈로그 장소 · 여행 전체 장소(중복 확인) · 활동 기록 2 · 그날 장소 · 취향 신호 insert · 장소 insert · `update trips` · COMMIT |
| `POST /api/trip-places/insert` | 12 | 사용자 · 기준 장소+여행+멤버 · 카탈로그 장소 · 활동 기록 2 · 그날 장소 · 취향 신호 insert · 장소 insert · `update trips` · 뒤 장소 2곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/optimize-route` | 12 | 사용자 · 여행+멤버 · 일차 · 그날 장소 · 활동 기록 2 · `update trips` · 장소 4곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/restore` | 12 | 사용자 · 여행+멤버 · 일차 · 그날 장소 · 활동 기록 2 · `update trips` · 장소 4곳 update · COMMIT |
| `PATCH /api/trip-places/{id}/order` | 11 | 사용자 · 장소+여행+멤버 · 그날 장소 · 활동 기록 2 · `update trips` · 장소 4곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/video-places` | 11 | 사용자 · 여행+멤버 · 영상 장소 · 일차 · 여행 전체 장소(중복 확인) · 그날 장소 · 활동 기록 2 · 장소 insert · `update trips` · COMMIT |
| `PATCH /api/trips/{id}/title` | 10 | 사용자 · 여행+멤버 · 활동 기록 2 · 사용자 · `update trips` · COMMIT · (응답) 장소 목록 · 일차 목록 · 여행 |
| `POST /api/trip-places/{id}/replace` | 10 | 사용자 · 장소+여행+멤버 · 카탈로그 장소 · 활동 기록 2 · 알림 목록 · 취향 신호 insert · `update trips` · `update trip_places` · COMMIT |
| `DELETE /api/trip-places/{id}` | 8 | 사용자 · 장소+여행+멤버 · 알림 목록 · 활동 기록 2 · `update trips` · `delete trip_places` · COMMIT |
| `PATCH /api/trip-places/{id}/details` | 7 | 사용자 · 장소+여행+멤버 · 활동 기록 2 · `update trips` · `update trip_places` · COMMIT |
| `POST /api/trips` | 7 | 사용자 · `insert trips` · 일차 3개 insert · `insert trip_members` · COMMIT |

왕복이 가장 많은 다섯 API의 합은 32 + 16 + 12 + 12 + 12 = 84다(12는 넷이 같아 어느 셋을 골라도 84).
자주 쓰는 순서는 메모 고치기(여행 장소를 볼 때 30%), 순서 바꾸기(10%), 여행 고치기 레시피(만들기·날짜·이름·삭제)다.

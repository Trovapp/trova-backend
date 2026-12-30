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

## 결정

여행 쓰기 요청의 응답, 상태 코드, 권한 확인, 버전 충돌 409, 변경 기록 최근 100개, 커밋 뒤 실시간 알림은 그대로 두고
DB에 보내는 문장 수만 줄인다. 표 구조, 연결 수, 입장 8칸, JVM 설정, 전역 Hibernate 설정은 바꾸지 않는다.

1. **변경 기록은 문장 하나로 넣고 정리한다.** `insert` 다음 `delete ... offset 100 rows` 두 문장을 `MERGE` 한 문장으로 바꾼다.
   원천은 "넣기 전 이전 기록 중 최근 99개 밖의 id"와 null 한 줄이다. 맞는 줄은 지우고, null 줄로 새 기록을 넣는다.
   한 문장이 넣기 전 상태를 보므로 결과는 예전과 같이 새 기록을 포함해 최근 100개다. 지울 줄을 다른 요청이 먼저 지웠으면
   PostgreSQL은 그 줄을 "맞지 않음"으로 다시 보는데, `when not matched and s.id is null` 조건 때문에 그 줄로는 넣지 않는다.
   `MERGE ... WHEN MATCHED THEN DELETE`는 PostgreSQL 15 이상이 필요하다. 운영은 PostgreSQL 17이다(`TripCollabConcurrencyPostgresTest` 설명).
   H2(시험 DB)도 같은 문장을 받는다.
2. **고치는 사람의 사용자 행을 따로 읽지 않는다.** 쓰기 API도 `CurrentUserService.resolveUserId`(ADR 0036)로 ID만 받는다.
   서비스는 여행을 읽을 때 주인과 멤버의 사용자 행을 `join fetch`로 같이 읽고, 기록·알림에 필요한 사용자(이름)는 그 영속성 컨텍스트에서 꺼낸다.
   `@EntityGraph`의 `members.user`는 멤버의 user_id만 읽고 사용자 행을 join하지 않아, 쓰기 경로는 명시적 조회
   (`TripRepository.findWithMembers`, `TripPlaceRepository.findForEdit`)를 쓴다.
3. **함께 쓰는 것은 한 번에 읽는다.** 일차가 있는 API는 일차·여행·주인·멤버를 한 조회로(`findWithTripByTripIdAndDay`),
   순서 바꾸기·끼워 넣기는 장소와 그날 장소 전부를 한 조회로(`findDayOfPlace`) 읽는다. 장소 추가·영상 장소 담기는 중복 확인에 읽은
   여행 전체 장소에서 그날 장소를 고른다. 비면 여행만 다시 읽어 예전과 같은 403(멤버 아님)·409(If-Match)·404를 가린다.
   읽기를 기록보다 앞당겼지만 형제 장소를 바꾸는 것은 여전히 기록 뒤다(T104·T105 잠금 순서). 그 사이 다른 편집이 커밋되면
   여행 버전이 달라 이 요청은 예전처럼 409로 끝난다.
4. **여행 삭제는 표마다 문장 하나로 지운다.** 알림·장소·일차·재구성 기록·공유 링크를 `delete ... where trip`으로 지운다.
   여행 행은 예전처럼 `for update`로 먼저 잡는다. 한 문장 삭제는 영속성 컨텍스트를 거치지 않으므로, 같은 트랜잭션에 여행·사용자 말고
   다른 객체가 올라와 있으면(탈퇴가 여행을 차례로 지울 때, 관리자 조치) 예전처럼 읽어서 하나씩 지운다.
5. **날짜 바꾸기는 잠금과 주인 읽기를 한 문장으로, 일차 UPDATE는 JDBC 배치로 보낸다.** `for no key update of t1_0`로 여행 행만 잠근다.
   멤버까지 outer join으로 붙이면 Hibernate가 읽은 뒤 따로 잠그는 follow-on 잠금(PostgreSQL에서도)으로 바꿔 잠그기 전 값을 읽게 되므로
   멤버는 잠근 뒤 따로 읽는다. 배치는 이 트랜잭션에서만 켠다(`Session.setJdbcBatchSize`).
6. **날짜·이름 바꾸기 응답은 같은 트랜잭션에서 여행 상세와 같은 한 조회로 만든다.** 서비스가 끝에서 flush해 오른 버전이 실린다.
   예전에는 커밋 뒤 장소 목록·일차 목록·여행을 따로 읽었다. 이 조회 한 번 동안 여행 행 잠금을 더 쥔다.

모두 서버 쪽 준비된 문장이나 세션 상태를 쓰지 않아 PgBouncer 트랜잭션 풀링에서 그대로 동작한다. JDBC 배치는 pgjdbc가 한 번에 보내고
줄마다 바뀐 행 수를 돌려주므로 버전 검사도 그대로다.

## 미루지 않은 이유

변경 기록 정리를 뒤로 미루는 방법(몇 번에 한 번만 정리, 커밋 뒤 다른 스레드나 정기 작업에서 정리)도 봤다. 미루면 기록이 잠시 100개를
넘고, 정리 전에 서버가 죽거나 재시작하면 그 여행의 다음 정리까지 넘친 채 남는다. 커밋 뒤 정리는 연결을 한 번 더 빌리고 트랜잭션도 하나 더
든다. MERGE는 편집과 같은 트랜잭션의 한 문장이라 실패하면 기록과 정리가 함께 되돌려지고, 재시작해도 남는 일이 없다. 그래서 미루지 않았다.

## 고친 뒤 왕복 수

같은 시험(`TripWriteRoundTripTest`, PostgreSQL 17 판 `TripWriteRoundTripPostgresTest`도 같은 값)으로 셌다. 시험은 이 값을 상한으로 두어
다시 늘면 실패한다.

| API | 전 | 후 | 후 차례 |
|---|---:|---:|---|
| `DELETE /api/trips/{id}` | 32 | 10 | `trips for update` · 여행+주인+멤버 · 알림 · 장소 · 일차 · 재구성 · 공유 링크 · `delete trip_members` · `delete trips` · COMMIT |
| `PATCH /api/trips/{id}/dates` | 16 | 9 | `trips for no key update`+주인 · 멤버 · 일차 목록 · 변경 기록 · `update trips` · 일차 update 배치 · 알림 목록 · (응답) 상세 한 번 · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/places` | 12 | 8 | 일차+여행+멤버 · 카탈로그 장소 · 여행 전체 장소 · 변경 기록 · 취향 신호 insert · 장소 insert · `update trips` · COMMIT |
| `POST /api/trip-places/insert` | 12 | 9 | 그날 장소+여행+멤버 · 카탈로그 장소 · 변경 기록 · 취향 신호 insert · 장소 insert · `update trips` · 뒤 장소 2곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/optimize-route` | 12 | 9 | 일차+여행+멤버 · 그날 장소 · 변경 기록 · `update trips` · 장소 4곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/restore` | 12 | 9 | 일차+여행+멤버 · 그날 장소 · 변경 기록 · `update trips` · 장소 4곳 update · COMMIT |
| `PATCH /api/trip-places/{id}/order` | 11 | 8 | 그날 장소+여행+멤버 · 변경 기록 · `update trips` · 장소 4곳 update · COMMIT |
| `POST /api/trips/{tripId}/days/{day}/video-places` | 11 | 7 | 일차+여행+멤버 · 영상 장소 · 여행 전체 장소 · 변경 기록 · 장소 insert · `update trips` · COMMIT |
| `PATCH /api/trips/{id}/title` | 10 | 5 | 여행+주인+멤버 · 변경 기록 · `update trips` · (응답) 상세 한 번 · COMMIT |
| `POST /api/trip-places/{id}/replace` | 10 | 8 | 장소+여행+멤버 · 카탈로그 장소 · 변경 기록 · 알림 목록 · 취향 신호 insert · `update trips` · `update trip_places` · COMMIT |
| `DELETE /api/trip-places/{id}` | 8 | 6 | 장소+여행+멤버 · 알림 목록 · 변경 기록 · `update trips` · `delete trip_places` · COMMIT |
| `PATCH /api/trip-places/{id}/details` | 7 | 5 | 장소+여행+멤버 · 변경 기록 · `update trips` · `update trip_places` · COMMIT |
| `POST /api/trips` | 7 | 7 | 고치지 않음(아래) |

왕복이 가장 많던 다섯 API의 합은 84에서 46으로 45% 줄었다(12였던 넷 중 가장 큰 셋 9 + 9 + 9로 셈).

### 계산한 예상(잰 값 아님)

- 왕복 한 번을 운영 측정값 약 31ms로 치면 요청 하나가 DB를 기다리는 시간은 메모 고치기 약 62ms, 순서 바꾸기 약 93ms,
  날짜 바꾸기 약 217ms, 이름 바꾸기 약 155ms, 여행 삭제(3일 × 4곳) 약 680ms 준다.
- 부하 시험 레시피 한 번으로 치면 여행 고치기(만들기·날짜·이름·빈 여행 삭제·동선 다듬기·되돌리기)는 77 → 49번(36% 감소),
  여행 장소 고치기(추가·순서·메모·끼워 넣기·교체·삭제 2·영상 담기·삭제, 임베딩 확인 3번 포함)는 90 → 66번(27% 감소)이다.
  빈 일차 3개 여행 삭제는 코드 경로로 세면 20 → 10이다.
- 입장 칸을 잡는 시간이 DB 왕복에 거의 비례한다면, 같은 초당 요청에서 두 레시피가 칸을 잡는 양도 그만큼 준다. 실제 값은 매니저가
  두 대로 잰다.

## 고치지 않은 것

- `POST /api/trips`(7): 여행·일차가 IDENTITY id라 Hibernate가 insert를 묶지 못한다. 묶으려면 DB마다 다른 여러 줄 insert가 필요하고,
  다섯 API에 들지 않으며 드물게 쓴다(여행 편집 2%).
- 장소 여러 곳 update(순서 바꾸기·동선 다듬기·되돌리기·끼워 넣기): `TripPlace`가 `@DynamicUpdate`라 Hibernate가 배치하지 않는다.
  엔티티는 이 작업의 범위 밖이다. 바꾸면 하루 장소 n곳일 때 최대 n − 1번 더 준다.
- 장소 교체·삭제의 알림 목록: 대개 0줄이라 한 문장 갱신·삭제로 바꿔도 왕복 수가 같다.
- 장소 추가·끼워 넣기·교체의 임베딩 확인 조회 1번: `PlaceEmbeddingService`는 범위 밖이다.

## 맡은 일로 드러나 함께 고친 것

- 운영 지표 `trova.db.queries.per.request`가 변경 기록 문장(예전 2개)을 세지 않았다. MERGE 한 문장을 세도록 `RequestDbQueryMetrics.recordJdbcStatements(1)`을 부른다.
  배포 뒤 이 지표의 여행 쓰기 값에는 그 1이 더해지므로 배포 전 값과 비교할 때 감안한다. COMMIT은 여전히 세지 않는다.

## 지워진 사용자의 쓰기 요청(#720)

결정 2로 쓰기 API가 사용자 행을 읽지 않게 되자, 서버가 기억하는 사용자(ADR 0036)의 행과 멤버 행이 탈퇴가 아닌 다른 경로로
지워진 뒤 같은 토큰으로 고치면 멤버 확인에서 403 `TRIP_MEMBER_REQUIRED`가 났다. #714 전에는 사용자 행을 읽어 401이었다.

멤버 확인이 실패했을 때만 `existsById`로 사용자가 있는지 보고, 없으면 401로 이어지는 인증 예외를 던진다(`TripService.requireEditor`).
살아 있는 사용자가 멤버가 아니면 예전처럼 403이다. 멤버인 정상 요청에는 조회를 더하지 않아 위 왕복 수는 그대로이고, 늘어나는
조회 1번은 거절되는 요청에만 든다. 여행 삭제는 주인 확인 전에 `actor`가 사용자 행을 읽으므로 이미 401이었다.
읽기 API와 사용자 확인 캐시는 ADR 0036대로 두고, 이 경우에도 캐시에서 ID를 빼지 않는다.
없는 여행·장소 id로 부르면 멤버 확인까지 가지 않아 예전과 달리 401이 아니라 404다. 바뀌는 데이터는 없다.

## 전부터 있던 문제(고치지 않음)

- `TripRepository.findById`, `TripPlaceRepository.findById`, `TripReplanJobRepository.findById`의 `@EntityGraph` "members.user"는
  멤버의 사용자 행을 join하지 않는다. 멤버의 사용자 값(이름, 정지 여부)을 쓰는 읽기 경로는 사용자마다 조회가 더 나간다. 쓰기 경로만
  명시적 조회로 바꿨다.
- 탈퇴 한 번에 DB 왕복 약 119번(부하 시험 6.2). 여행 삭제의 한 문장 삭제는 탈퇴 경로에서는 쓰지 않는다(결정 4).

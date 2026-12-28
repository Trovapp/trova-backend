# 0076 읽기는 트랜잭션 없이 자동 커밋으로, 여러 SQL은 연결 하나로 보낸다

- 날짜 2026-12-16
- 상태 확정(T94)
- 이어 감: [0034](0034-place-list-scalar-read.md)·[0036](0036-known-users-id-cache.md)에서 목록·초안 조회를 트랜잭션 없이 보낸 방식을 사용자·여행·여행 장소·동의 단건 조회까지 넓힌다.
- 지킴: [0057](0057-trip-sse-slots-gap-quota.md) 하루 한도 차감, [0062](0062-user-list-cache.md) 목록 재사용과 커밋 무효화, [0070](0070-api-admission-limit.md)·[0075](0075-gap-recommendation-crowd.md) 입장 자리와 칸 규칙. 쓰기 트랜잭션은 바꾸지 않는다.
- 근거 측정: `docs/load-test/2026-12-split-machine/results.md` "DB 지연 31ms에서 200명이 무너지는 이유"

## 배경

- 운영 DB(Supabase, PgBouncer 트랜잭션 풀링)는 앱과 왕복 한 번이 약 31ms다. 쿼리 실행은 0.4~2.7ms라 응답 시간은 쿼리 수가 아니라 왕복 수가 정한다.
- Postgres 드라이버는 트랜잭션의 BEGIN을 첫 SQL과 같이 보내고 COMMIT을 따로 보낸다. 그래서 쿼리 하나짜리 읽기 트랜잭션도 왕복이 2번이다. 트랜잭션 없이(자동 커밋) 보낸 SQL은 1번이다.
- 31ms 회차에서 입장 자리 8개가 요청당 약 148ms를 써 초당 약 54건만 처리했고, 200명 수요(초당 약 71건)를 넘지 못해 503이 났다.
- Spring Data의 상속 메서드(`findById`, `existsById`)는 기본으로 읽기 전용 트랜잭션을 연다. 인터페이스에 직접 선언한 조회 메서드는 트랜잭션이 없다. 그래서 같은 홈 화면에서도 경로마다 왕복 수가 달랐다.

## 코드로 센 요청당 수(H2, 예열 뒤, 목록 재사용 없는 첫 조회)

`S1RoundTripCountTest`가 Hibernate 통계로 센다. 왕복 = SQL + 트랜잭션(COMMIT).

| 경로 | 전 SQL·트랜잭션·연결·왕복 | 후 |
|---|---|---|
| `GET /api/auth/me` | 1·1·1·2 | 1·0·1·1 |
| `GET /api/me/analytics-consent` | 1·1·1·2 | 1·0·1·1 |
| `GET /api/notifications` | 1·0·1·1 | 같음 |
| `GET /api/bookmarks` | 1·0·1·1 | 같음 |
| `GET /api/trips` | 2·0·2·2 | 2·0·1·2 |
| `GET /api/trip-drafts/auto` | 3·0·3·3 | 3·0·1·3 |
| `GET /api/places` | 1·0·1·1 | 같음 |
| `GET /api/places/pending` | 2·0·1·2 | 1·0·1·1 |
| `GET /api/trips/{id}` | 2·0·2·2 | 2·0·1·2 |
| `GET /api/trips/{id}/share-link` | 3·3·3·6 | 2·0·1·2 |
| `GET /api/bookmarks/folders` | 2·0·2·2 | 2·0·1·2 |
| `PATCH /api/trip-places/{id}/details`(메모) | 4·2·2·6 | 4·1·2·5 |
| `PATCH /api/trip-places/{id}/order` | 6·2·2·8 | 6·1·2·7 |

홈 8개는 왕복 14 → 11, 연결 12 → 8. 여행 화면 읽기 4개(상세·공유 링크·북마크·폴더)는 11 → 7, 연결 8 → 4.
장소 상세(`/api/trip-places/{id}/details`)는 외부 검색 때문에 테스트에서 재지 않았지만 같은 변경으로 사용자 확인과 여행 장소 조회가 각각 COMMIT 1번씩 줄어든다(코드 근거).

## 결정

1. **트랜잭션 밖에서 불리는 단건 조회는 `@Transactional(propagation = SUPPORTS, readOnly = true)`로 다시 선언한다.**
   `UserRepository.findById·existsById`, `TripRepository.findById`, `TripPlaceRepository.findById`, `AnalyticsConsentRepository.findById`.
   트랜잭션 밖에서는 자동 커밋 한 번으로 읽고, 쓰기 트랜잭션 안에서는 지금처럼 그 트랜잭션에 합류한다.
2. **한 줄 읽기 서비스의 읽기 전용 트랜잭션을 뺀다.** `AnalyticsConsentService.get`, `TripShareLinkService.getActive`.
3. **SQL 여러 개를 쓰는 읽기는 메서드에 `SUPPORTS`를 붙여 연결 하나를 같이 쓴다.** 트랜잭션은 만들지 않아 COMMIT이 없다.
   `TripService.listTripSummaries(Long)`, `AutoDraftQueryService.list`, `BookmarkService.listFolders(Long)`, `TripController.getTrip`, `TripShareLinkController.getShareLink`.
4. **공유 링크 조회는 사용자 행을 읽지 않는다.** `resolveUserId`(0036 메모리 확인)와 ID 기반 멤버 확인으로 바꾼다.
5. **진행 목록 조회는 작업의 사용자(즉시 로딩)를 같은 SQL로 채운다**(`@EntityGraph`). 뒤따르던 사용자 조회 1번이 없어진다.

## 왜 이 방법인가 (다른 선택지와 비교)

| 선택지 | 왕복 | 판단 |
|---|---|---|
| 요청의 조회를 읽기 전용 트랜잭션 하나로 묶기 | SQL N개면 N+1 | 쓰지 않음. 연결은 한 번만 빌리지만 COMMIT 1번이 남는다. Postgres 기본 격리(READ COMMITTED)는 SQL마다 새 스냅숏을 보므로 읽기를 트랜잭션으로 묶어도 일관성이 늘지 않는다. 같은 연결은 `SUPPORTS`로도 얻는다 |
| 트랜잭션 없이 `SUPPORTS`(고른 것) | N | 연결 하나, COMMIT 없음. 쓰기 트랜잭션 안에서 부르면 합류하므로 잠금 뒤 읽기(0057 한도 차감, 공유 링크 생성, 동의 변경)는 그대로다 |
| 저장소 기본 트랜잭션 전체 끄기(`enableDefaultTransactions = false`) | N | 쓰지 않음. 트랜잭션 밖에서 부르는 `save`·`delete`까지 트랜잭션을 잃어 쓰기 정합성이 경로마다 달라진다. 고칠 범위가 S1 밖으로 넓어진다 |
| open-in-view 켜기 | 요청당 연결 1번 | 쓰지 않음. 이미 꺼져 있다. 켜면 JSON 쓰기·외부 API 대기 동안에도 연결을 잡아 풀 10개가 먼저 찬다 |
| 필터 조회 합치기 | 0 | 해당 없음. JWT·정지·관리자 토큰 확인은 모두 메모리다. 필터에서 DB를 부르지 않는다 |
| 사용자 정보·동의를 메모리에 재사용 | 0 | 이번에는 하지 않음. 닉네임·사진·동의 변경의 무효화 규칙이 늘고 힙 144M이 빠듯하다. 효과를 보고 따로 정한다 |
| 드라이버 설정(`readOnlyMode` 등) | 그대로 | 쓰지 않음. BEGIN은 이미 첫 SQL에 붙어 가고, COMMIT 왕복은 설정으로 없어지지 않는다 |

## 환경과 맞는가

- PgBouncer 트랜잭션 풀링: 자동 커밋 SQL은 하나하나가 트랜잭션이라 풀러에 그대로 맞는다. `prepareThreshold=0`(서버 쪽 prepared statement 끔)은 바꾸지 않는다.
- Hikari 풀 10개: 연결을 빌리는 횟수가 줄고(홈 12 → 8), 한 번 빌린 동안의 왕복 수는 같거나 줄어 풀 점유 시간이 늘지 않는다.
- 지연 로딩: 트랜잭션 밖 조회는 전에도 메서드가 끝나면 분리된 엔티티를 돌려줬다. 바꾼 단건 조회는 멤버 확인에 필요한 값을 `@EntityGraph`로 이미 같이 읽는다.

## 한계와 확인

- 테스트는 H2에서 Hibernate가 센 SQL·트랜잭션·연결 수다. 실제 왕복 시간은 매니저가 31ms 지연 조건에서 전후를 번갈아 잰다.
- 계산(추정): S1 한 바퀴에서 줄어드는 왕복은 요청당 평균 약 0.6번(약 19ms)이다. 입장 자리 처리량은 초당 약 54건에서 약 62건으로 오른다. 200명 수요 71건에는 못 미칠 수 있어 503이 줄어드는 정도를 재고, 모자라면 사용자 정보 재사용이나 홈 요청 묶기를 다음 후보로 본다.
- 빈 시간 추천·대안 찾기·장소 사진 경로의 동작은 바꾸지 않았다.

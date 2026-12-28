# 여행 공동 편집 API

배포 전에 만든 보기용 링크도 활성 상태이면 같은 URL로 참여할 수 있다. 로그인한 사용자는 기존 인증 헤더를 사용한다. 멤버 상한 10명은 OWNER를 포함한다.

| 요청 | 성공 응답 |
| --- | --- |
| POST /api/public/trips/{token}/join | 200 `{"tripId":12}`. 요청 본문 없음. 이미 참여했으면 같은 응답 |
| GET /api/trips/{id}/members | 200 `[{"userId":7,"nickname":"민수","profileImageUrl":null,"role":"OWNER"}]` |
| DELETE /api/trips/{id}/members/{userId} | 204. OWNER가 EDITOR를 내보내거나 EDITOR가 본인 계정으로 나간다 |
| POST /api/trips/{id}/share-link/rotate | 200. 기존 share-link 응답 형태로 새 토큰 반환. 기존 토큰은 즉시 무효 |
| POST /api/public/trips/{token}/copy | 기존 201 응답 유지. 참여와 독립적으로 복사본 생성 |

여행 목록은 기존 카드 필드에 role, memberCount, members(최대 4명)를 추가한다. 여행 상세 및 일정 장소의 version은 숫자다. 변경 요청에는 마지막으로 읽은 대상의 버전을 `If-Match: "3"` 헤더로 보낸다. 이전 앱은 헤더를 생략할 수 있다.

| 상태 | 의미 |
| --- | --- |
| 401 | 인증 필요 |
| 403 | 비멤버 `{"code":"TRIP_MEMBER_REQUIRED"}`, OWNER 전용 작업 `{"code":"TRIP_OWNER_REQUIRED"}`, OWNER 나가기 `{"code":"TRIP_OWNER_CANNOT_LEAVE"}`, 남의 예약 표시 풀기 `{"code":"BOOKING_UNMARK_FORBIDDEN"}` |
| 404 | 없는 대상 또는 무효 링크. 편집 중에 여행이 삭제된 경우와 지워진 여행의 실시간 연결(표 발급·스트림)도 404 |
| 409 | 10명 상한 `{"code":"MEMBER_LIMIT"}`, 버전 충돌 `{"code":"VERSION_CONFLICT","latest":{...}}`, 버전을 쓰지 않는 요청(멤버 내보내기·나가기, 공유 링크)이 동시 변경에 밀린 경우 `{"code":"CONCURRENT_UPDATE"}`. `CONCURRENT_UPDATE`는 아무것도 바뀌지 않았으니 같은 요청을 다시 보내면 된다 |
| 429 | 공개 링크 요청 한도 초과. Retry-After 초 뒤 재시도 |

여행 삭제 및 링크 해제·재발급은 OWNER 전용이다. 편집과 AI 요청은 EDITOR도 가능하고 한도는 요청한 사용자에게 적용한다.

## 편집 응답의 여행 버전

성공한 공동 편집 요청은 커밋한 여행의 버전을 십진수 응답 헤더 `X-Trip-Version`으로 돌려준다. 앱은 이 값을 해당 여행의 캐시에 저장한다. 예를 들어 장소 메모 수정 응답의 헤더가 `X-Trip-Version: 8`이고 장소 JSON이 `"version": 3`이면 다음 여행 제목 변경에는 `If-Match: "8"`, 같은 장소 메모 변경에는 `If-Match: "3"`을 보낸다. 연속 요청은 앞 요청의 응답을 받은 뒤 보낸다.

| 성공한 작업 | 응답에서 읽을 값 |
| --- | --- |
| 제목·날짜 변경 | 헤더와 여행 상세 본문의 version이 같은 여행 버전 |
| 장소 추가·영상 장소 추가·메모/시간·순서 변경·교체·중간 삽입 | 여행 버전은 헤더, 장소 버전은 응답 장소의 version. 대화와 대안 추천을 적용할 때도 같은 편집 API 사용 |
| 일차 최적화·복원 | 여행 버전은 헤더, 장소별 버전은 배열의 각 version |
| 장소 삭제·멤버 나가기/내보내기·링크 끄기 | 204 응답의 헤더 |
| 참여·링크 생성/재조회(POST)·재발급 | 응답 헤더. 이미 참여했거나 기존 링크를 돌려주면 현재 버전 유지 |

여행 자체를 삭제하면 버전을 보관할 대상도 삭제된다. 재구성 접수와 대화 응답은 제안을 생성한다. 같은 여행에서 같은 옵션으로 재구성을 진행 중이면 다른 멤버도 같은 jobId를 받고, 새 작업을 시작한 사용자에게만 한도를 차감한다.

대안 요청의 추천 설명은 요청자의 선호를 반영할 수 있다. 같은 재구성 jobId를 조회할 때는 실행자만 후보의 `recommendationReason`을 받는다. 다른 멤버에게도 후보 장소·일정 정보는 반환되며 앱은 설명이 비어 있으면 생략한다. 이 규칙은 이미 저장된 결과에도 적용된다.

장소 상세 GET이 영상 장소의 카탈로그 ID를 처음 연결해도 여행·장소 편집 버전은 유지된다. 영상에서 만든 여행을 조회하거나 다시 확정하면, 같은 영상 장소가 공동 여행에 있어도 요청자 소유의 기존 여행을 찾아 반환한다.

## 참여·재발급 오류 예시

| 요청과 조건 | 상태와 응답 예시 |
| --- | --- |
| join, 로그인하지 않음 | 401. 응답 본문이 비어 있을 수 있음 |
| join, 무효화된 토큰 | 404. 기본 JSON 오류 응답의 예시 필드 `{"status":404,"error":"Not Found","path":"/api/public/trips/old-token/join"}` |
| join, 열한 번째 멤버 | 409 `{"code":"MEMBER_LIMIT"}`. 이미 참여한 사용자는 200 |
| join, 공개 요청 한도 초과 | 429, `Retry-After: 60`, 빈 본문 |
| rotate, EDITOR 또는 비멤버 | 403. 기본 JSON 오류 응답의 예시 필드 `{"status":403,"error":"Forbidden","path":"/api/trips/12/share-link/rotate"}` |
| rotate, 없는 여행 | 404. 기본 JSON 오류 응답의 예시 필드 `{"status":404,"error":"Not Found","path":"/api/trips/12/share-link/rotate"}` |

인증·권한·리소스 오류는 HTTP 상태로 처리한다. 편집 충돌은 `VERSION_CONFLICT`, 인원 상한은 `MEMBER_LIMIT`, 버전과 무관한 요청의 동시 변경 충돌은 `CONCURRENT_UPDATE` 코드로 구분한다.

403은 본문의 `code`로 이유를 나눈다(2026-12-22, T100). 상태는 예전과 같은 403이라 `code`를 모르는 앱도 그대로 동작한다. 문구는 `message`에 함께 온다.

| code | 언제 | 앱 처리 예 |
| --- | --- | --- |
| `TRIP_MEMBER_REQUIRED` | 멤버가 아닌 사람의 여행·장소·멤버·링크·실시간 알림 요청. 내보내졌거나 나간 뒤의 요청과 멤버가 아닌 사람의 OWNER 전용 작업 포함 | 여행을 목록에서 빼고 "이 여행에서 빠졌어요" |
| `TRIP_OWNER_REQUIRED` | EDITOR가 여행 삭제, 링크 끄기·다시 켜기·재발급, 다른 멤버 내보내기 | 여행은 그대로 두고 "여행을 만든 사람만 할 수 있어요" |
| `TRIP_OWNER_CANNOT_LEAVE` | OWNER가 자기 자신을 멤버에서 뺌 | 나가기 대신 삭제 안내 |
| `BOOKING_UNMARK_FORBIDDEN` | 체크한 사람이나 OWNER가 아닌 멤버가 예약 표시를 풂 | `message`를 그대로 표시 |

예약 표시와 나머지 편집이 겹칠 때의 규칙과 점검 결과는 [QA 기록](../qa/2026-12-22-collab-booking-server-exceptions.md)에 있다. 여러 사람이 같은 여행을 같은 순간에 편집할 때의 결과는 [동시 편집 QA 기록](../qa/2026-12-23-collab-concurrency.md)에 있다. 같은 여행의 편집은 장소가 달라도 동시에 하나만 성공하고 나머지는 409 `VERSION_CONFLICT`를 받는다. 동선 복원 `POST /api/trips/{id}/days/{day}/restore`는 없는 일차면 404, 그날 장소 목록이 달라졌으면 409 `CONFLICT`다.

## 앱 요청 예시

친구가 장소 메모를 편집할 때는 여행 상세의 해당 장소에서 읽은 version을 보낸다.

```http
PATCH /api/trip-places/52/details
Authorization: Bearer <access-token>
Content-Type: application/json
If-Match: "4"

{"memo":"오후에 만나기"}
```

200이면 응답 장소의 새 version을 사용한다. 409의 `latest`는 `GET /api/trips/{id}`와 같은 여행 상세 객체다. 최신 일정을 적용한 후 사용자가 다시 시도할 때 갱신된 버전을 보낸다. 여행 이름·날짜·삭제, 일차 일정 추가·최적화·복원에는 여행 버전을 사용한다. 장소 교체·삭제·순서·시간·메모에는 해당 장소 버전, 중간 삽입에는 afterTripPlaceId의 장소 버전을 사용한다. 잘못된 형식의 버전은 400이다.

```json
[{"id":12,"title":"강릉","startDate":"2026-11-24","endDate":"2026-11-25","placeCount":1,
  "regions":["강릉"],"role":"EDITOR","memberCount":2,
  "members":[{"userId":7,"nickname":"민수","profileImageUrl":null,"role":"OWNER"},
             {"userId":8,"nickname":"지수","profileImageUrl":null,"role":"EDITOR"}]}]
```

편집자는 GET share-link 및 기존 링크를 반환하는 POST share-link를 쓸 수 있다. 꺼진 링크를 다시 켜거나 기존 링크를 rotate 하는 작업에는 OWNER가 필요하다. 링크를 끄거나 교체해도 기존 멤버는 유지된다. 나간 멤버가 유효한 링크를 다시 열면 재참여할 수 있다.

## 실시간 변경 알림

여행 상세 화면에서 `GET /api/trips/{id}/events`를 연다. 네이티브 앱은 Authorization Bearer 헤더를 사용한다. PWA는 같은 인증으로 `POST /api/trips/{id}/events/ticket`을 호출해 200 응답 `{"ticket":"…"}`을 받고, EventSource로 `/api/trips/{id}/events?ticket=…`를 연다. 표는 발급받은 여행에서 60초 동안 한 번 쓸 수 있다. 연결 시점에도 멤버여야 한다. 인증 실패·표 만료·재사용은 401이다. 여행이 없으면(지워진 여행 포함) 404, 여행은 있는데 멤버가 아니면 403이다. 순서는 다른 여행 API와 같아 여행이 없으면 멤버 여부와 상관없이 404이고, 지우기 전에 받은 표로 열어도 404다(2026-12-22, T101). 403의 본문은 다른 여행 API처럼 `{"code":"TRIP_MEMBER_REQUIRED"}`이고, 표 발급 응답과 `Accept`에 `application/json`이나 `*/*`가 있는 스트림 요청에 실린다. EventSource처럼 `text/event-stream`만 받는 요청은 JSON 본문을 받을 수 없어 상태 코드(403 또는 404)만 온다. 앱(trova-app main)은 표 발급이나 스트림이 404이면 여행 상세를 다시 받는다. 그것도 404이면 삭제 안내를 보인 뒤 화면을 떠나고, 그 전까지는 1초부터 두 배씩 늘려 최대 30초 간격으로 다시 연결을 예약한다. 열린 스트림은 여행이 지워지면 `TRIP_DELETED` 변경 이벤트를 마지막으로 받고 끝난다. 다만 스트림을 여는 확인과 등록 사이에 여행이 지워지면 그 스트림은 삭제 이벤트를 받지 못하고 하트비트(25초 간격)가 닫는다. 지워진 여행은 첫 하트비트에서 한 번 더 기다리므로 늦으면 두 번째 하트비트, 최대 약 50초 뒤에 닫힌다. 미사용 표(사용자당 8개) 또는 전체 연결 상한(256개) 초과는 429다. 같은 사용자의 연결이 3개라면 종료 중이 아닌 가장 오래된 연결에 `replaced` 종료 이벤트를 보낸 뒤 닫고 새 연결을 200으로 받는다. 같은 사용자가 최근 `app.trip-events.replacement-cooldown`(기본 `30s`) 안에 이미 교체했고 다시 3개 상한에 도달하면 기존 연결을 유지하고 새 연결은 429로 거절한다. 쿨다운이 지나면 다시 교체할 수 있으며 다른 사용자에게는 영향을 주지 않는다. 전체 상한에 도달해도 같은 사용자의 3개 슬롯 안에서 교체는 허용하되, 아직 끝나지 않은 writer가 512개에 도달하면 교체 요청도 429다. 세션으로 인증했다면 로그아웃하거나 세션이 무효가 된 뒤에는 발급받은 표를 쓸 수 없고 열린 연결도 다음 전송 전에 종료된다. 느린 연결의 송신 대기열이 차면 서버가 연결을 닫는다.

```text
event:ready
data:{"version":8}

event:changed
data:{"tripId":12,"version":9,"actorId":7,"actorName":"민수","type":"PLACE_ADDED","summary":"장소를 추가했어요"}

:heartbeat

```

교체되는 연결의 마지막 이벤트는 다음과 같다. 앱은 `replaced`를 받으면 EventSource/재시도 루프를 종료하고 **자동 재접속하지 않는다**. 화면은 "다른 기기에서 열림" 상태로 두며, 사용자가 직접 다시 열 때만 새 구독을 만든다. 이 클라이언트 처리는 별도 앱 작업이다. v11 앱은 `replaced`를 모르고 약 1초 후 다시 접속하므로, 서버의 사용자별 교체 쿨다운은 재접속이 서로를 계속 밀어내는 현상을 제한한다. 쿨다운 중 429를 받은 v11 앱은 기존 재시도 backoff(최대 30초)를 적용하며, 기기 하나를 바꾸는 첫 교체는 바로 허용한다. 이미 단절되거나 쓰기가 막힌 연결에는 종료 이벤트 도착을 보장하지 않는다.

```text
event:replaced
data:{"reason":"connection_limit"}

```

만든 사람이 `DELETE /api/trips/{id}`로 여행을 삭제하면 커밋 후 마지막 `changed` 프레임의 `type`은 `TRIP_DELETED`이고, `version`은 삭제 직전 여행 버전보다 1 크다. 예를 들어 삭제 직전 버전이 9이면 마지막 데이터는 다음과 같다.

```json
{"tripId":12,"version":10,"actorId":7,"actorName":"민수","type":"TRIP_DELETED","summary":"여행을 삭제했어요"}
```

삭제 당시 멤버가 열어 둔 연결은 이 프레임을 보낸 뒤 닫힌다. 앱은 해당 여행을 상세·목록에서 제거하고 구독을 종료한다. 삭제 알림은 기존 Expo 토큰을 등록한 다른 멤버에게 한 번 발송하며, 여행 상세를 보고 있거나 최근 편집 푸시를 받았어도 대상에 포함된다. 알림을 눌렀을 때 삭제된 여행 상세로 이동하지 않는다.

25초 간격의 주석은 연결 유지용이다. 앱은 changed 수신 시 상세를 다시 조회한다. 재연결·포그라운드 복귀 때도 상세를 조회하고, 웹 재연결에는 새 표를 발급받는다. 버전은 여행 단위다. CORS 응답에서 `X-Trip-Version`과 `Retry-After`를 읽을 수 있다.

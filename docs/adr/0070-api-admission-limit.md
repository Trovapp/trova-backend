# 0070 API 요청은 동시 처리 수를 넘으면 잠깐만 줄 세우고, 그래도 못 받으면 503 + Retry-After로 바로 거절한다

- 날짜 2026-12-05
- 상태 확정(이슈 #619, T69 — 사용자가 선택지 1 "상한 8·최대 10초 대기·대기 100·503 + Retry-After 5초"를 골랐다, 2026-12-05).
  같은 날 대기 100 측정에서 거절이 모두 `queue_full`이라 사용자가 "대기 줄을 늘려 다시 재기"를 골라 기본 대기를 400으로 바꿔 쟀다(T69 수정 1).
  두 측정을 비교한 뒤 사용자가 **대기 100 + 앱이 503 `Retry-After`를 받으면 5초 뒤 자동 다시 시도**로 확정했다(T69 수정 2, 2026-12-05). 기본 대기는 다시 **100**이다.
- 일부 바뀜: 4항의 "빈 시간 추천은 묶어 둔다"는 [0075](0075-gap-recommendation-crowd.md)로 바뀌었다(공용 자리 8개 중 최대 3개를 쓰는 칸, 합은 8 그대로, 2026-12-16).
- 대체: [0037](0037-prod-jvm-memory-and-capacity-decisions.md)의 "503 빠른 거절은 넣지 않는다"(#13 해결안 중 하나). Tomcat 스레드 수(기본 200)는 그대로 둔다 — 줄은 이 필터 안에서 선다.
- 관련: [0037](0037-prod-jvm-memory-and-capacity-decisions.md)(동시 사용자 한계 판단), [0040](0040-prod-heap-cap-144m.md)(힙 144MiB), [0066](0066-heavy-path-concurrency-limit.md)(무거운 경로 503), 메모리 시리즈 [2단계](../memory-diet/02-pools/README.md)·[4단계](../memory-diet/04-burst/README.md)

## 배경 — 4단계 몰림 100명에서 무엇이 무너졌나

4단계 원본(복제 0.125 CPU, c5, `docs/memory-diet/04-burst/raw/replica/click/run-click-1/`)을 다시 읽었다.

- **요청을 모두 받아들인다.** Tomcat 스레드 기본 200개가 홈 100명(800건)을 한꺼번에 처리 중으로 둔다(살아 있는 스레드 최대 254).
- **DB 연결 10개 앞에 최대 134개가 줄을 섰다.** 앱 로그 `HikariPool-1 - Connection is not available, request timed out after 30000ms (total=10, active=10, idle=0, waiting=134)`. 홈 100명 1회차에 DB 연결 30초 시간 초과로 서버가 500을 12건 냈다(여행 100명 7건). k6는 30초에 먼저 끊었으므로 "응답 없음"으로만 보였다(4단계 표의 5xx 0은 클라이언트 쪽 숫자).
  연결을 잡은 스레드도 CPU 0.125를 200개 스레드와 나눠 쓰므로 연결을 오래 잡는다.
- **힙이 비지 않아 Full GC가 연달아 돈다.** 홈 100명 동안(21:01:24~21:02:26, 62초) Full GC 4번(5.5·3.5·4.2·4.9초)으로 멈춤 합 약 19초(31%). Full GC 뒤에도 87~100MiB가 남아(쉴 때 약 81MiB) 다음 GC까지 여유가 40~50MiB뿐이었다. 처리 중인 요청이 많을수록 남는 객체가 늘어난다.
- **모두 함께 늦게 끝난다.** CPU를 모두가 나눠 쓰므로 홈 100명 중앙값이 27.4초였다. 50명(400건)은 필요한 CPU가 30초 안에 들어가 p95 22~25초로 버텼고, 100명은 들어가지 못해 처리 중이던 요청 대부분이 함께 30초를 넘겼다.
- 쿼리 수 문제는 아니다. 홈 8개·여행 5개 요청은 이미 예열 뒤 SQL 1~2회로 줄여 두었다(#476·#482, ADR 0036·0062). 오류 스택도 8개 경로에 고루 퍼져 있었다.

## 결정

1. `/api/**` 요청을 **동시에 N개만 처리**한다(`ApiAdmissionFilter`, 단일 JVM 공정 세마포어).
   - 기본 N = 8. DB 연결 10개보다 작게 두어, 요청이 몰려도 영상 분석·Kafka·스케줄 작업이 쓸 연결 2개가 남는다.
2. 자리가 없으면 **최대 W초**(기본 10초) 먼저 온 순서로 기다린다. 기다리는 요청이 Q개(**기본 100**)를 넘으면 기다리지 않고 바로 거절한다.
   - 대기 100은 **앱 쪽 `Retry-After` 다시 시도와 짝**이다. 서버는 넘치는 요청을 빨리 거절해 가볍게 유지하고, 앱이 503을 받으면 5초 뒤 한 번 더 묻는다(trova-app 별도 작업).
   - 근거(메모리 6단계, 후 회차 2번의 8경우 합, 원본 `docs/memory-diet/06-home-trip-burst/raw/queue-100/`·`raw/queue-400/`):
     - 대기 100: 성공 1,162·1,159건, 503 1,243·1,246건(사유가 집계된 경우 모두 `queue_full` — 당시 `increase()` 집계라 몇 경우는 0으로 빠짐), Full GC 3·2번, 홈 100명 p95 5.6초, 응답 없음 0·DB 연결 대기 0.
     - 대기 400: 성공 2,089·2,088건, 503 316·317건(모두 `wait_timeout`), Full GC 17·16번(전 19번), 홈 100명 p95 14.5~16.2초(전 18.3~19.5초), 응답 없음 0·DB 연결 대기 0.
   - 400은 성공을 늘리지만 홈 p95와 Full GC가 고치기 전 수준으로 돌아간다. 몰릴 때 서버를 가볍게 두고 다시 시도는 앱이 맡는 쪽을 골랐다.
   - 기다리는 요청은 Tomcat 스레드를 하나씩 잡고 있다. Tomcat 스레드 기본 200개라 필터 안 대기는 측정 최대 195개에서 멈췄고, 그 너머는 Tomcat 쪽에서 기다린다(그 시간은 W에 들어가지 않는다).
3. 거절은 `503` + `Retry-After`(기본 5초), 본문 `{"code":"SERVER_BUSY","message":...}`. 의도한 거절이라 INFO로 남긴다.
4. 묶지 않는 것(메서드 + 경로 전체 일치, 목록은 `ApiAdmissionFilter.UNLIMITED`):
   - `/api/**` 밖(actuator·정적 파일 등), `OPTIONS`(사전 요청은 앞의 CORS 필터가 답해 여기까지 오지 않는다).
   - SSE(`GET /api/trips/*/events`, `POST /api/conversations/*/messages/stream`) — 연결을 오래 잡아 자리를 막는다. 비동기 응답은 비동기를 시작하면 자리를 돌려준다.
   - 장소 사진(`GET /api/{places|trip-places|saved-places}/*/photos`) — 이미 0066의 `HeavyWorkLimiter` 상한·503이 있다(이중 제한 방지). `HeavyWorkLimiter`로 묶인 경로는 지금 이것 하나다.
   - **외부 API를 요청 스레드에서 기다리는 경로**(PR #621 검수 M1, 2026-12-06): `POST /api/conversations/*/messages`(Gemini, 읽기 제한 20초), `GET /api/{places|trip-places|saved-places}/*/details`(구글 장소·리뷰 요약), `GET /api/places/search`, `POST /api/recommendations`, `GET /api/trip-places/*/alternatives`, `POST /api/trips/*/days/*/weather-check`(날씨), `GET /api/admin/analytics/**`(PostHog·Prometheus 대리 조회, 0069).
     - 이유: 이 요청은 CPU·DB가 아니라 바깥 응답을 수 초~20초 기다린다. 8개가 동시에 걸리면(예: Gemini가 느린 날 대화 8건) 자리를 모두 붙잡아 홈·목록까지 10초 줄을 서다 503을 받는다. 이 상한이 막으려는 것(처리 중 요청이 CPU·DB 연결·힙을 나눠 써 다 같이 늦어지는 것)과 다른 원인이다.
     - 대신 이 경로들은 사용자 하루 한도(`DailyQuotaService`, 장소 호출)·관리자 분당 한도·Gemini 한도가 따로 있고, 상세는 0027의 진행 중 작업 공유가 있다. 이 PR 전과 같은 상태로 돌아갈 뿐이다.
     - 빼지 않은 것: 빈 시간 추천(`…/gap-recommendations`)은 구글을 부를 수 있지만 여행을 열 때마다 불리는 화면 조회이고 대부분 DB에서 끝나며, 6단계 측정의 여행 몰림 5개 요청에 들어 있었다. 그래서 묶어 둔다.
     - 다른 방법(고르지 않음): 외부 API 경로만의 작은 별도 칸(0066처럼 `HeavyWorkLimiter` lane)을 두는 것. 지금은 이 경로들의 몰림 측정이 없어 상한 값을 정할 근거가 없다 — 아래 "다시 볼 조건".
5. 지표: `trova.admission.enabled`(1·0), `trova.admission.active`, `trova.admission.max`, `trova.admission.waiting`, `trova.admission.rejected`(`reason`=queue_full·wait_timeout·interrupted — interrupted는 서버가 닫히며 기다리던 요청 스레드가 끊긴 경우).
6. 설정으로 끄거나 바꾼다: `APP_ADMISSION_ENABLED`, `APP_ADMISSION_MAX_CONCURRENT`, `APP_ADMISSION_MAX_WAIT_MS`, `APP_ADMISSION_MAX_QUEUE`, `APP_ADMISSION_RETRY_AFTER_SECONDS`.

## 이유

- 원인이 "한꺼번에 다 받아서 다 같이 늦게 끝나는 것"이므로, 받는 수를 줄이는 것이 원인에 맞는 가장 작은 변경이다.
- 처리 중 요청을 8개로 두면 먼저 온 요청은 곧 끝나고(나눠 쓰는 CPU가 적음), 처리 중 객체가 줄어 Full GC가 덜 돌고, DB 연결 대기 30초 시간 초과(숨은 500)가 없어진다.
- 감당 못 하는 요청은 30초 매달리는 대신 몇 초 안에 503 + `Retry-After`를 받는다(메모리 시리즈 목표 1: "감당 못 하는 요청은 429/503 + Retry-After로 정상 거절").
- 운영(0037 실측: 100명 p95 1.1초)에서는 요청 하나가 수십 ms라 8개 동시면 거의 기다리지 않는다. 그래서 평소에는 동작이 바뀌지 않고 몰릴 때만 바뀐다(측정으로 확인할 것). 외부 API를 기다려 수 초씩 걸리는 경로는 이 전제에 맞지 않아 4항에서 뺐다.

## 비교한 대안

| 대안 | 판단 |
|---|---|
| Tomcat 스레드만 줄이기(예: 40) | 2단계에서 재 봤고 응답 없음이 줄지 않았다. 줄은 Tomcat 접속 대기열로 옮겨갈 뿐 거절이 없다 |
| DB 연결 대기 3초 + 503(2단계 후A) | 뒤 작업(영상 분석)도 같은 풀을 써서 실패했다(사용자 결정 12-03으로 넣지 않음). 이 안은 HTTP 요청만 묶고 뒤 작업에는 연결 2개를 남긴다 |
| 거절 없이 줄만 세우기(W 무한) | Full GC·숨은 500은 줄지만, 넘치는 몫은 여전히 30초 뒤 끊긴다 |
| 요청 하나를 더 가볍게 | 쿼리는 이미 1~2회다. 0.125 CPU에서 100명을 30초 안에 처리하려면 요청당 비용을 절반 이하로 줄여야 하는데 그만한 후보가 없다 |
| 기록만 | 4단계와 같은 무너짐이 남는다 |
| 대기 400(T69 수정 1에서 재 봄) | 성공 8경우 합 약 1,160 → 2,090건, 거절은 모두 10초 대기 초과. 하지만 필터 안에서 최대 195개가 기다리며 홈 100명 p95 14.5~16.2초·Full GC 16~17번(전 19번)으로 돌아왔다. Tomcat 스레드 200개 구성에서는 사실상 "대기 수로는 거절하지 않음"이라 넣지 않음(원본 `raw/queue-400/`) |

## 앱 영향

- 몰릴 때 홈·여행 화면의 일부 요청이 503을 받는다. 앱 `apiFetch`는 503을 `ApiError`로 바꾸어 화면 오류로 보인다. `Retry-After`(5초) 뒤 자동으로 다시 묻게 하는 것은 대기 100과 짝인 결정이고, 구현은 trova-app 별도 작업이다(0066 사진과 같은 방식, 이 PR 범위 밖).
- 구현: `limits/ApiAdmissionFilter.java`, 설정 `application.yml`의 `app.admission.*`, 거절 로그는 `ApiErrors`에서 INFO.
  - 필터 위치(PR #621 검수 M2·M3로 바꿈, 2026-12-06): Spring Security 체인 안 `CorsFilter` 바로 뒤(`SecurityConfig.addFilterAfter`), 서블릿 필터 자동 등록은 끈다. 그래서 순서는 IP 한도(`IpRateLimitFilter`, 429) → CORS → 이 필터(503) → 인증이다.
    - IP 한도 뒤: 한 IP가 몰아 보내도 429로 먼저 끊겨 대기 줄 100을 채우지 못한다(처음에는 이 필터가 앞이라 IP 한도를 넘은 요청도 10초 줄을 섰다).
    - CORS 뒤: PWA 웹앱(0044, `APP_WEB_APP_URL`)·관리자 웹(`app.admin-web-url`)은 API와 다른 출처라, 503에 CORS 머리가 없으면 브라우저가 응답을 버려 `Retry-After`를 읽지 못한다. 이제 503에도 `Access-Control-Allow-Origin`과 노출 머리 `Retry-After`(`SecurityConfig.corsFor`)가 붙는다. 사전 요청은 CORS 필터가 답해 자리를 쓰지 않는다.
    - 인증 앞: 거절에 드는 일은 여전히 작다(앞에 도는 것은 메모리만 쓰는 필터). 토큰 없는 요청도 몰리면 401이 아니라 503이다.
    - IP 한도의 429에는 여전히 CORS 머리가 없다(이 PR 전부터, 이 결정 범위 밖).
    - 실제 서버 순서 테스트: `ApiAdmissionOrderServerTest`.
- 측정: [메모리 6단계](../memory-diet/06-home-trip-burst/README.md)(윈도우 Docker 복제, ABBA 4회).
  - 대기 100(기본값): 응답 없음 0, 100명 DB 연결 대기 168~177 → 0, Full GC 5~10 → 0~1번, p95 5.1~8.7초. 대신 503이 늘어 성공 수가 줄었다(홈 100명 800 → 216·218건, 홈 25명에서도 7~9% 거절). 사유가 집계된 경우 거절은 모두 `queue_full`, `wait_timeout` 0.
  - 측정은 필터 위치를 옮기고 외부 API 경로를 빼기 전 코드로 했다. 측정 부하에는 영향이 작다고 본다(6단계 README "한계").
  - 대기 400(비교 측정): 성공이 8경우 합 1,159~1,162 → 2,088~2,089건(전 2,271~2,307건의 약 91%). 홈은 100명까지 503 0·성공 800건. 503은 여행 25·50·100명에서만 316~317건, 모두 `wait_timeout`. 응답 없음 0·DB 연결 대기 0은 그대로. 대신 Full GC가 8경우 합 2~3 → 16~17번(전 19번)으로 돌아왔고, 컨테이너 최대 메모리는 같았다(485 → 487MiB).

## 다시 볼 조건

- 운영 지표 `trova.admission.rejected`가 평소에도 0이 아니면 N·W를 다시 본다.
- 서버를 옮기거나(A1 등) DB 연결 수를 바꾸면 N을 다시 맞춘다.
- `trova.admission.waiting`이 몰리지 않은 평시에도 0이 아니면, 오래 걸리는 경로가 자리를 붙잡는지 본다. 외부 API를 부르는 경로를 새로 만들면 4항 목록에 넣을지 정한다.
- 4항에서 뺀 외부 API 경로가 몰려 메모리·DB 연결이 문제가 되면, 그 경로만의 작은 칸(`HeavyWorkLimiter` lane)을 둔다.

## 되돌리기

`APP_ADMISSION_ENABLED=false`.

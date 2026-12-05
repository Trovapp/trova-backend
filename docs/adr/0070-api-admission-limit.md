# 0070 API 요청은 동시 처리 수를 넘으면 잠깐만 줄 세우고, 그래도 못 받으면 503 + Retry-After로 바로 거절한다

- 날짜 2026-12-05
- 상태 확정(이슈 #619, T69 — 사용자가 선택지 1 "상한 8·최대 10초 대기·대기 100·503 + Retry-After 5초"를 골랐다, 2026-12-05)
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
2. 자리가 없으면 **최대 W초**(기본 10초) 먼저 온 순서로 기다린다. 기다리는 요청이 Q개(기본 100)를 넘으면 기다리지 않고 바로 거절한다.
3. 거절은 `503` + `Retry-After`(기본 5초), 본문 `{"code":"SERVER_BUSY","message":...}`. 의도한 거절이라 INFO로 남긴다.
4. 묶지 않는 것:
   - `/api/**` 밖(actuator·정적 파일 등).
   - SSE(여행 변경·대화 카드) — 연결을 오래 잡아 자리를 막는다. 비동기 응답은 비동기를 시작하면 자리를 돌려준다.
   - 장소 사진(`/photos`) — 이미 0066의 별도 상한·503이 있다.
5. 지표: `trova.admission.active`, `trova.admission.waiting`, `trova.admission.rejected`(`reason`=queue_full·wait_timeout).
6. 설정으로 끄거나 바꾼다: `APP_ADMISSION_ENABLED`, `APP_ADMISSION_MAX_CONCURRENT`, `APP_ADMISSION_MAX_WAIT_MS`, `APP_ADMISSION_MAX_QUEUE`, `APP_ADMISSION_RETRY_AFTER_SECONDS`.

## 이유

- 원인이 "한꺼번에 다 받아서 다 같이 늦게 끝나는 것"이므로, 받는 수를 줄이는 것이 원인에 맞는 가장 작은 변경이다.
- 처리 중 요청을 8개로 두면 먼저 온 요청은 곧 끝나고(나눠 쓰는 CPU가 적음), 처리 중 객체가 줄어 Full GC가 덜 돌고, DB 연결 대기 30초 시간 초과(숨은 500)가 없어진다.
- 감당 못 하는 요청은 30초 매달리는 대신 몇 초 안에 503 + `Retry-After`를 받는다(메모리 시리즈 목표 1: "감당 못 하는 요청은 429/503 + Retry-After로 정상 거절").
- 운영(0037 실측: 100명 p95 1.1초)에서는 요청 하나가 수십 ms라 8개 동시면 거의 기다리지 않는다. 그래서 평소에는 동작이 바뀌지 않고 몰릴 때만 바뀐다(측정으로 확인할 것).

## 비교한 대안

| 대안 | 판단 |
|---|---|
| Tomcat 스레드만 줄이기(예: 40) | 2단계에서 재 봤고 응답 없음이 줄지 않았다. 줄은 Tomcat 접속 대기열로 옮겨갈 뿐 거절이 없다 |
| DB 연결 대기 3초 + 503(2단계 후A) | 뒤 작업(영상 분석)도 같은 풀을 써서 실패했다(사용자 결정 12-03으로 넣지 않음). 이 안은 HTTP 요청만 묶고 뒤 작업에는 연결 2개를 남긴다 |
| 거절 없이 줄만 세우기(W 무한) | Full GC·숨은 500은 줄지만, 넘치는 몫은 여전히 30초 뒤 끊긴다 |
| 요청 하나를 더 가볍게 | 쿼리는 이미 1~2회다. 0.125 CPU에서 100명을 30초 안에 처리하려면 요청당 비용을 절반 이하로 줄여야 하는데 그만한 후보가 없다 |
| 기록만 | 4단계와 같은 무너짐이 남는다 |

## 앱 영향

- 몰릴 때 홈·여행 화면의 일부 요청이 503을 받는다. 앱 `apiFetch`는 503을 `ApiError`로 바꾸어 화면 오류로 보인다. `Retry-After` 뒤 다시 묻게 하는 것은 trova-app 별도 작업이다(0066 사진과 같은 방식, 이 PR 범위 밖).
- 구현: `limits/ApiAdmissionFilter.java`(필터 순서 `HIGHEST_PRECEDENCE + 5` — 인증·IP 한도보다 먼저), 설정 `application.yml`의 `app.admission.*`, 거절 로그는 `ApiErrors`에서 INFO.
- 측정: [메모리 6단계](../memory-diet/06-home-trip-burst/README.md).

## 다시 볼 조건

- 운영 지표 `trova.admission.rejected`가 평소에도 0이 아니면 N·W를 다시 본다.
- 서버를 옮기거나(A1 등) DB 연결 수를 바꾸면 N을 다시 맞춘다.

## 되돌리기

`APP_ADMISSION_ENABLED=false`.

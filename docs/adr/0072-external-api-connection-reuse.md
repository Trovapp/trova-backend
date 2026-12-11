# 0072 Google Places·카카오 로컬 호출은 연결을 다시 쓰는 JDK HttpClient로, 시작 뒤 예열하고 45초마다 키 없는 요청으로 연결을 유지한다

- 날짜 2026-12-12
- 상태 확정(T85 — 매니저 지시, 사용자 승인으로 진행)
- 관련: [0020](0020-spring-ai-for-gemini-calls.md)(Gemini는 OkHttp HTTP/1.1, #253), [0057](0057-trip-sse-slots-gap-quota.md)(빈 시간 검색 한도 — 바꾸지 않음),
  측정 [docs/monitoring/2026-12-12-external-connection-reuse](../monitoring/2026-12-12-external-connection-reuse/README.md)

## 배경

T84 뒤 운영 p95(빈 시간 401ms·대안 433ms)의 남은 꼬리는 Google 근처 검색이었다. 운영 `api_call_logs`의 Google 응답 시간이 약 65~110ms와 약 240~276ms
두 무리로 갈렸고, 재시작 직후 첫 호출은 520ms였다. 두 클라이언트는 `SimpleClientHttpRequestFactory`(HttpURLConnection)를 썼다.

이 노트북에서 API 키 없이(Google 403·카카오 401, 과금 없음) 잰 결과(자세한 표는 측정 문서):

- HttpURLConnection은 요청 간격 4초까지만 연결을 다시 쓰고 6초부터는 매번 새로 맺는다(서버가 Keep-Alive 헤더를 주지 않아 JDK 기본 5초).
- Google: 다시 쓴 연결 72~83ms, 새 연결 152~321ms(DNS 0·TCP 31~38·TLS 43~55ms에 새 연결 첫 요청 자체가 111~293ms). 첫 호출 717~781ms.
  카카오: 다시 쓴 연결 6~17ms, 새 연결 26~56ms.
- 서버가 쉬는 연결을 두는 시간: Google 120초 유지·240초 닫힘, 카카오 50~60초 유지·120초 닫힘.

## 결정

1. `GooglePlacesApiClientImpl`·`KakaoLocalApiClientImpl`은 JDK `HttpClient`(`JdkClientHttpRequestFactory`, `PooledHttpClient`)를 쓴다.
   - 클라이언트마다 연결 풀 하나. HTTP/1.1 고정(HTTP/2에서 운영만 시간 초과였던 #253 기록), 리다이렉트 안 따름.
   - 연결 제한 3초·읽기 제한 5초·재시도(429·5xx·연결 오류 3회)·요청과 응답 내용은 그대로.
     읽기 제한은 "응답을 받을 때까지 5초"로 걸린다(예전은 소켓 읽기 사이 5초) — 응답이 작아 실제 차이는 없다.
   - 다른 외부 클라이언트(`RestClientConfig`를 쓰는 날씨·혼잡도·사진 등)는 이번에 바꾸지 않는다.
2. 서버 `main()`에서 `jdk.httpclient.keepalive.timeout`을 90초로 둔다(JDK 21 기본 30초, `-D`로 정했으면 그 값). JVM 안 모든 JDK HttpClient에 적용된다
   (웹 푸시·시작 예열 포함 — 쉬는 연결을 더 오래 둘 뿐이다).
3. `ExternalConnectionWarmup`: ApplicationReady 뒤 데몬 스레드에서 두 클라이언트의 연결 풀로 **키·인증 헤더 없이** 기본 주소 `GET /`를 보낸다
   (두 곳 모두 404 — 과금·호출 한도·`api_call_logs`에 잡히지 않음). 이후 `app.external-warmup.keepalive-interval`(기본 45초)마다 같은 요청으로 연결을 유지한다.
   - 45초: 카카오가 연결을 유지한 가장 긴 확인 간격(50~60초)과 클라이언트 90초보다 짧다. 하루 약 1,920건씩, 모두 키 없는 요청.
   - 실패해도 시작을 막지 않고 경고 로그만. `app.external-warmup.enabled=false`로 끄고, 간격 0이면 시작할 때 한 번만 맺는다. 테스트 설정에서는 끈다.

## 고른 이유 — 후보 비교

| 후보 | 새 의존성 | 쉬는 연결 유지 시간 | 판단 |
|---|---|---|---|
| JDK HttpClient(`JdkClientHttpRequestFactory`) | 없음 | 시스템 속성 하나(JVM 전체), 기본 30초 | **선택** — 의존성 0, Spring 기본 지원, 측정으로 재사용 확인 |
| Apache HttpClient 5 풀 | `httpclient5` 추가(`build.gradle` 변경, 묻고 해야 함) | 클라이언트별로 정함 | 설정은 가장 세밀하지만 의존성·JAR 증가가 이번 문제 크기에 비해 크다 |
| OkHttp | google-genai를 따라 들어와 있을 뿐 직접 선언 안 함 | 클라이언트별 `ConnectionPool`(기본 5분) | Spring 7에는 `OkHttp3ClientHttpRequestFactory`가 없어 어댑터를 직접 써야 하고, 전이 의존성에 기대게 된다 |

JDK HttpClient의 유지 시간이 JVM 전체 설정이라는 점은 서버 `main()`에서 한 번 정하는 것으로 받아들였다. 주기적 유지 요청이 연결을 계속 쓰므로 실제로 필요한 유지 시간은 45초면 된다.

## 결과

- 예상: 운영에서 Google 호출의 240~276ms 무리(새 연결)가 72~110ms 무리로 옮겨 간다(요청 하나에 약 90~250ms 절약). 재시작 직후 첫 호출 520ms도 예열로 사라진다.
  운영 확인은 배포 뒤 매니저가 `api_call_logs`로 한다.
- 남는 것: 동시에 여러 검색이 나가면 풀에 없는 몫만큼 새 연결을 맺는다(그 연결도 90초 동안 다시 쓰임). 서버가 연결을 닫는 순간과 요청이 겹치면 연결 오류로 기존 재시도가 한 번 돈다.
- 테스트: 로컬 HTTPS 시험 서버(`CountingHttpsServer`)가 센 TLS 연결 수로 "연속 요청 재사용", "예열 뒤 6초 지나 온 첫 요청도 새 연결 없음"을 고정한다.

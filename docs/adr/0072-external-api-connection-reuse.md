# 0072 Google Places·카카오 로컬 호출은 연결을 다시 쓰는 JDK HttpClient로, 운영에서 시작 뒤 예열하고 24초마다 키 없는 요청으로 연결을 유지한다

- 날짜 2026-12-12
- 상태 확정(T85 — 매니저 지시, 사용자 승인으로 진행). 같은 날 PR #644 검증 지적으로 수정 1 반영(전역 시스템 속성 제거, 아래 "수정 1")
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
   - 연결 제한 3초·읽기 제한 5초·재시도(429·5xx·연결 오류 3회)·요청 내용(메서드·경로·쿼리·키·FieldMask·Content-Type·JSON 본문)·응답 해석은 그대로.
   - 다른 외부 클라이언트(`RestClientConfig`를 쓰는 날씨·혼잡도·사진 등)는 이번에 바꾸지 않는다.
2. **JDK 연결 유지 시간(`jdk.httpclient.keepalive.timeout`)은 건드리지 않는다**(JDK 21 기본 30초). 이 값은 JVM 전체 static이라
   웹 푸시(VAPID, POST)·이미지 받기 등 JDK HttpClient를 쓰는 다른 기능에도 걸린다. 상대 서버가 그보다 먼저 연결을 닫으면 재사용한 연결로 보낸 POST가 실패할 수 있어,
   다른 기능의 동작은 main과 완전히 같게 둔다.
3. `ExternalConnectionWarmup`: ApplicationReady 뒤 데몬 스레드에서 두 클라이언트의 연결 풀로 **키·인증 헤더 없이** 기본 주소 `GET /`를 보낸다
   (두 곳 모두 404 — 과금·호출 한도·`api_call_logs`에 잡히지 않음). 이후 `app.external-warmup.keepalive-interval`(기본 **24초**)마다 같은 요청으로 연결을 유지한다.
   - 24초 = JDK 기본 유지 시간 30초의 80%. 연결이 30초 쉬는 일이 없어 풀에서 빠지지 않고, 서버 쪽 유지 시간(Google 120초+, 카카오 60초 전후)보다도 짧다.
     하루 3,600건씩(두 곳 합 7,200건), 모두 키 없는 404 요청.
   - 주기가 실제 유지 시간(`-D`로 정했으면 그 값) 이상이면 시작할 때 경고 로그를 남긴다.
   - **운영에서만 기본으로 켠다**: `app.external-warmup.enabled`가 비어 있으면 `app.instance-name`이 `prod`일 때만 켠다(운영은 이미 `APP_INSTANCE_NAME=prod`,
     이 레포는 Spring 프로필을 쓰지 않는다). 로컬·테스트는 꺼져 외부로 요청을 보내지 않는다. 설정값(`APP_EXTERNALWARMUP_ENABLED=true/false`)이 있으면 그대로 따른다.
     기본 끔으로 둔 이유: 로컬 서버·테스트가 쓸데없이 Google·카카오로 요청을 보내지 않게 하고, 운영 배포 설정은 바꾸지 않아도 되게.
   - 어떤 예외·Error가 나도 경고 로그 한 줄만 남기고 다음 주기를 계속한다(`scheduleWithFixedDelay`는 작업이 던지면 이후 주기를 조용히 멈춘다).
     간격 0이면 시작할 때 한 번만 맺는다.

### 읽기 제한 5초의 의미 변경

Spring 7 `JdkClientHttpRequestFactory.setReadTimeout`은 요청 하나 전체(연결 맺기 포함, 응답 본문을 다 읽을 때까지)에 5초로 걸린다.
예전 HttpURLConnection은 연결 3초와 별도로 "소켓 읽기 사이 5초"였다(최악 3초 + 5초 이상). 연결 제한 3초는 그대로 따로 걸린다.

영향 없음으로 본다: 운영 `api_call_logs`의 Google 응답은 약 65~276ms, 재시작 직후 첫 호출도 520ms였고, 이 노트북 측정의 새 연결 최악(첫 호출)도
Google 781ms·카카오 409ms다 — 5초의 1/6 이하. 5초를 넘으면 `ResourceAccessException`으로 기존 재시도(3회)가 돈다. 그래서 값은 바꾸지 않는다.

### 전송 계층의 차이(요청 내용은 같음)

로컬 HTTPS 시험 서버로 받은 요청을 비교했다: 메서드·경로·쿼리·키·FieldMask·Content-Type·JSON 본문·chunked 본문 전송은 main과 같다.
다른 것은 전송 라이브러리가 붙이는 헤더뿐이다 — main은 `Accept: */*`·`Connection: keep-alive`·`User-Agent: Java/21`,
지금은 `Accept-Encoding: gzip, deflate`(Spring 7 기본)·`User-Agent: Java-http-client/21`. 압축 응답을 풀어서 읽는 것도 테스트로 고정했다.

## 고른 이유 — 후보 비교

| 후보 | 새 의존성 | 쉬는 연결 유지 시간 | 판단 |
|---|---|---|---|
| JDK HttpClient(`JdkClientHttpRequestFactory`) | 없음 | 시스템 속성 하나(JVM 전체), 기본 30초 | **선택** — 의존성 0, Spring 기본 지원, 측정으로 재사용 확인 |
| Apache HttpClient 5 풀 | `httpclient5` 추가(`build.gradle` 변경, 묻고 해야 함) | 클라이언트별로 정함 | 설정은 가장 세밀하지만 의존성·JAR 증가가 이번 문제 크기에 비해 크다 |
| OkHttp | google-genai를 따라 들어와 있을 뿐 직접 선언 안 함 | 클라이언트별 `ConnectionPool`(기본 5분) | Spring 7에는 `OkHttp3ClientHttpRequestFactory`가 없어 어댑터를 직접 써야 하고, 전이 의존성에 기대게 된다 |

JDK HttpClient의 유지 시간이 JVM 전체 설정이라는 점은 **바꾸지 않고**, 유지 주기를 기본 유지 시간보다 짧게 두는 것으로 풀었다.

## 수정 1 (PR #644 검증 지적)

처음 안은 서버 `main()`에서 `jdk.httpclient.keepalive.timeout=90`을 두고 45초마다 유지 요청을 보냈다. 검증에서 이 전역 속성이 웹 푸시 등 다른 JDK HttpClient
사용처에도 걸려 "원래 되던 기능"의 동작을 바꾼다는 지적이 나와, 속성을 지우고 주기를 24초로 줄였다. 다시 잰 결과 Google은 240초 간격까지 모두 재사용, 카카오는 대부분 재사용이고 간격과 무관하게 가끔(9번 중 3번) 카카오 쪽 정리로 새 연결(약 40ms)이었다(측정 문서 3-1).

## 결과

- 예상: 운영에서 Google 호출의 240~276ms 무리(새 연결)가 72~110ms 무리로 옮겨 간다(요청 하나에 약 90~250ms 절약). 재시작 직후 첫 호출 520ms도 예열로 사라진다.
  운영 확인은 배포 뒤 매니저가 `api_call_logs`로 한다.
- 남는 것: 동시에 여러 검색이 나가면 풀에 없는 몫만큼 새 연결을 맺는다(그 연결은 30초 안에 다시 쓰이지 않으면 풀에서 빠진다). 서버가 연결을 닫는 순간과 요청이 겹치면
  연결 오류로 기존 재시도가 한 번 돈다.
- 테스트(로컬 HTTPS 시험 서버 `CountingHttpsServer`가 센 TLS 연결 수):
  - 연속 요청 재사용, "유지 주기 < 유지 시간이면 2분 간격에도 연결 하나", "예열이 없으면 유지 시간 뒤 새 연결" — 시간은 1/10로 줄이고 유지 시간은 서버가 쉬는 연결을 닫는 것으로 흉내.
  - 두 클라이언트의 요청 내용·응답 해석·오류 상태 처리(429·5xx 재시도, 403·401·400 즉시 실패)·gzip 응답 — main의 HttpURLConnection으로 바꿔도 같은 테스트가 통과한다.
  - 예열이 Error·런타임 예외를 던져도 다음 주기를 계속, 운영에서만 기본으로 켬.

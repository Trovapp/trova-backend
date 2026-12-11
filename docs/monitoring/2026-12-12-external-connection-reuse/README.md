# 외부 호출 연결 재사용 측정 (T85, 2026-12-12)

T84 뒤 운영 p95(빈 시간 401ms·대안 433ms)의 남은 꼬리인 Google 근처 검색이 **새 연결(TCP+TLS)을 매번 맺어서** 느린지 숫자로 확인하고,
고친 클라이언트를 같은 방법으로 다시 쟀다. 결정은 [ADR 0072](../../adr/0072-external-api-connection-reuse.md).

## 방법

- 이 노트북(Windows, JDK 21.0.13, 한국 가정용 회선)에서 [`ConnectionProbe.java`](ConnectionProbe.java)로 잰다. **API 키를 넣지 않는다** —
  Google `POST /v1/places:searchNearby`는 403, 카카오 `GET /v2/local/search/keyword.json`은 401로 끝나 과금·호출 한도와 무관하다.
- 새 연결 여부는 클라이언트 쪽 SSLContext가 TLS 소켓·엔진을 만든 수로 센다(`NEW`/`reused`).
- `client` 모드: 요청 → N초 쉼 → 요청을 간격마다 반복. `phases`: 원시 소켓으로 DNS·TCP·TLS·첫 요청과 같은 소켓의 다음 요청 시간.
  `idle`: 원시 TLS 소켓으로 요청 → N초 쉼 → 같은 소켓으로 다시 요청해 **서버가** 쉬는 연결을 얼마나 두는지.
- 원본 출력은 [`raw/`](raw/)— 윈도우 콘솔 코드페이지 **CP949**로 저장돼 한글 라벨은 `iconv -f CP949 -t UTF-8`로 읽는다. 실행 예(UTF-8로 남기기):
  `java -Dstdout.encoding=UTF-8 ConnectionProbe.java client urlconn google 1 4 6 10 30 60`

한계: 운영 서버(Oracle)가 아니라 노트북에서 쟀다. 운영의 절대 시간은 다르지만 "새 연결이 재사용보다 얼마나 비싼가"와 "몇 초 쉬면 끊기나"는 같은 구조다.
운영 `api_call_logs`의 두 무리(65~110ms / 240~276ms)와 이 측정의 재사용(68~113ms) / 새 연결(152~380ms)이 같은 모양이다.

## 1. 가설 확인 — 새 연결 vs 재사용 (고치기 전)

### 새 연결의 단계별 시간 (`phases`, 8회)

| 대상 | DNS | TCP | TLS | 새 연결 첫 요청 | **새 연결 합계** | **같은 연결 다음 요청** |
|---|---|---|---|---|---|---|
| Google (1회차, 차가움) | 7ms | 37ms | 290ms | 293ms | 628ms | 75ms |
| Google (2~8회차) | 0ms | 31~38ms | 43~55ms | 111~289ms | **189~380ms** | **71~113ms** |
| 카카오 (1회차, 차가움) | 14ms | 12ms | 246ms | 36ms | 309ms | 7ms |
| 카카오 (2~8회차) | 0ms | 5~11ms | 8~18ms | 51~60ms | **67~85ms** | **5~8ms** |

- Google은 TCP+TLS(약 80~90ms)에 더해 **새 연결의 첫 요청 자체가 느리다**(111~293ms vs 재사용 71~113ms). 응답 헤더 `Server-Timing: gfet4t7; dur=220`(새 연결)도 같은 방향.
- 첫 호출 600~780ms는 JVM 안 TLS·HTTP 클래스 적재, DNS, 첫 핸드셰이크가 겹친 값(운영 재시작 직후 520ms와 같은 종류).

### 지금 클라이언트(HttpURLConnection)의 요청 간격별 재사용

| 간격 | Google | 카카오 |
|---|---|---|
| 연속 | reused 77~80ms | reused 8~9ms |
| 1초 | reused 76ms | reused 10ms |
| 4초 | reused 83ms | reused 9ms |
| **6초** | **NEW 321ms** | **NEW 34ms** |
| 10초 | NEW 168ms | NEW 26ms |
| 30초 | NEW 158ms | NEW 35ms |
| 60초 | NEW 152ms | NEW 45ms |
| 첫 호출 | NEW 717ms | NEW 409ms |

- **가설 맞음**: HttpURLConnection은 서버가 `Keep-Alive: timeout=` 헤더를 주지 않으면(Google·카카오 모두 안 줌) 쉬는 연결을 **5초**만 둔다(`http.keepAlive.time` 미설정 기본).
  간격이 5초를 넘으면 매번 새로 맺어 Google은 **약 80~250ms**를 더 쓴다.

### 서버가 쉬는 연결을 두는 시간 (`idle`)

| 쉰 시간 | Google | 카카오 |
|---|---|---|
| 10~50초 | (30초) 유지 | 유지(10·15·20·25·30·40·50초, 각 1~2회) |
| 60초 | 유지 | 유지 |
| 120초 | 유지 | **닫음** |
| 240초 이상 | **닫음**(240·300·400·600초) | 닫음 |

### JDK HttpClient(후보)의 간격별 재사용

| 설정 | 연속~25초 | 35초 | 60초 | 120초 | 240초 |
|---|---|---|---|---|---|
| 기본(keepalive 30초), Google | reused 75~80ms | NEW 174ms | NEW 160ms | | |
| keepalive 900초, Google | reused | | reused 77ms | reused 75ms | NEW 376ms(서버가 닫음) |
| 기본, 카카오 | reused 8~46ms(2회차 15·20·25초 모두 reused) | NEW 48ms | NEW 56ms | | |

- 카카오 1회차의 25초 `NEW`는 2회차(15·20·25·20·25초 모두 reused)와 서버 유지 측정(50초까지 유지)에서 다시 나오지 않았다. 한 번의 서버 쪽 연결 정리로 본다.

## 2. 판단

- 클라이언트를 연결 풀이 있는 JDK HttpClient로 바꾸면 30초 안의 간격은 재사용된다.
- 그러나 운영 호출은 드문드문하다(T84 뒤 구간 43건). 30초보다 긴 간격의 첫 호출은 여전히 새 연결이므로 **주기적 유지가 필요하다**.
  서버 유지 시간(Google 120초+, 카카오 60초 전후)보다 짧은 **45초마다 키 없는 `GET /`**(두 곳 모두 404, 과금 없음)를 보내고,
  클라이언트 쪽 유지 시간은 그보다 넉넉한 **90초**(`jdk.httpclient.keepalive.timeout`, 서버 `main()`)로 둔다.

## 3. 고친 뒤 (`--keepalive=90 --warm --ping=45`, 서버와 같은 설정)

| 간격 | Google(45초 유지 요청) | Google(유지 요청 없음) | 카카오(45초 유지 요청) |
|---|---|---|---|
| 예열 `GET /` | NEW 579ms, 404 | NEW 593ms, 404 | NEW 311ms, 404 |
| 예열 2초 뒤 첫 호출 | **reused 72ms** | reused 81ms | reused 10ms |
| 1초 | reused 71ms | reused 72ms | reused 9ms |
| 5초 | reused 72ms | reused 74ms | reused 10ms |
| 10초 | reused 70ms | reused 88ms | reused 9ms |
| 30초 | reused 68ms | reused 75ms | reused 21ms |
| 60초 | reused 67ms | reused 79ms | reused 9ms |
| 120초 | **reused 91ms** | NEW 306ms | **reused 36ms** |
| 240초 | **reused 78ms** | — | **reused 8ms** |

- 고치기 전(HttpURLConnection)은 6초부터 NEW(Google 152~321ms)였고, 고친 뒤에는 45초 유지 요청 덕에 **240초 간격까지 모두 재사용**(67~95ms)이다.
- 유지 요청이 없으면 클라이언트 유지 시간(90초)을 넘는 120초에서 다시 NEW 306ms — 주기적 유지가 필요하다는 2의 판단과 맞다.
- 첫 호출: 고치기 전 717ms(NEW) → 고친 뒤 예열이 579ms를 대신 치르고 사용자 첫 호출은 72ms(재사용).

## 테스트로 고정한 것

로컬 HTTPS 시험 서버(`CountingHttpsServer`, 연결마다 만드는 SSLEngine 수 = TLS 핸드셰이크 수)로 Google·카카오 각각:

| 테스트 | 고친 코드 | main과 같은 HttpURLConnection | 변형(요청마다 새 HttpClient = 재사용 끔) |
|---|---|---|---|
| 연속 요청 3개 → 연결 1개 | 통과 | 통과(5초 안이라 재사용) | **실패**(3개) |
| 키 없는 예열 → 6초 쉼 → 첫 요청도 연결 1개, 예열에는 키·인증 헤더 없음 | 통과 | **실패**(2개) | **실패**(2개) |

## 4. 기대 효과 (운영 확인은 배포 뒤 매니저)

- 운영 Google 호출의 240~276ms 무리(새 연결)가 65~110ms 무리로 옮겨 간다 — 새 연결이던 호출 하나에 약 **130~200ms** 절약.
  T84 뒤 43건 중 9건(21%)이 240ms 이상이었으므로, 빈 시간·대안 p95(401·433ms)에서 Google 몫이 그만큼 줄 것으로 본다(빈 시간 p95 약 250~300ms 예상).
- 재시작 직후 첫 호출 520ms → 예열이 대신 치르므로 사용자 첫 호출은 재사용 시간.
- 카카오는 새 연결 비용이 작아(약 20~40ms) 효과도 작다.
- 확인 방법: `api_call_logs`에서 Google 응답 시간 분포가 한 무리(약 65~110ms)로 모이는지, 서버 로그 `외부 연결 예열: ... status=404`.

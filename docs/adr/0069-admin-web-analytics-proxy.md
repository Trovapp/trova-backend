# 0069 관리자 웹 지표 — PostHog·Grafana 조회를 운영 서버가 읽기 전용 키로 대신

- 날짜 2026-12-04
- 상태 확정(이슈 #609, T64 — 사용자 요청 "관리자 페이지 주소(admin.trovapp.workers.dev)는 두고 디자인은 로컬 관리자 http://127.0.0.1:4317/#/overview 대로", 2026-12-04)
- 관련: [0012](0012-admin-dashboard-web.md)(관리자 웹 토큰·`AdminGuard`), [0019](0019-admin-web-no-cloudflare-access.md)(한 겹 인증), [0039](0039-direct-otlp-metrics-and-external-health-check.md)(Grafana Cloud로 지표 보내기), [0059](0059-analytics-consent-and-deletion.md)(PostHog 삭제용 키 이름), [0068](0068-admin-web-logout-and-trip-title-mask.md)(관리자 웹 로그아웃)

## 배경

- 로컬 관리자(Trovapp/trova-admin, 비공개)는 맥에서만 도는 Node 서버가 `~/.trova-posthog.env`·`~/.trova-grafana.env`의 키로
  PostHog(HogQL)와 Grafana Cloud Prometheus를 조회해 사용자 지표·서버·AI 화면을 보여 준다.
- 관리자 웹(trova-frontend `admin-web/`, Cloudflare 정적 사이트)으로 같은 화면을 옮기려면 키가 필요하지만, 정적 사이트에 넣으면
  키가 브라우저로 나간다.

## 결정

### 1. 운영 서버가 관리자 인증 뒤에서 대신 조회

- `GET /api/admin/analytics/dashboard?period=7|30|90`, `/server?period=`, `/server/status`, `/status`(기간 기본 30, 그 밖은 400,
  `refresh=1`이면 마지막 실제 조회가 30초보다 오래됐을 때만 캐시를 건너뜀, §3). 모두 첫 줄에서 `AdminGuard.requireAdmin` — 관리자 웹 토큰 + 관리자 명단 + 관리자당 분당 한도(기존 120회).
  `AdminEndpointsSecurityTest` 전수 검사에 포함된다. CORS는 기존 관리자 웹 설정(`/api/admin/*`) 그대로.
- **응답 JSON은 trova-admin `/api/dashboard`·`/api/server`·`/api/server/status`·`/api/status`와 같다**(필드 이름·단위·null 처리,
  `shared/types.ts`). 관리자 웹이 같은 화면 코드를 쓰도록. 외부 조회 실패도 200으로 `{ ok: false, error }`를 주고 화면은 그 카드만 실패로 보인다.
  - 다른 점은 두 군데뿐: 상태 응답의 `keyFile`은 파일 경로 대신 "운영 서버 환경 변수(…)" 설명, `missing`에 나오는 이름은 아래 환경 변수 이름.
- HogQL·PromQL·변환 규칙은 trova-admin `server/`를 그대로 옮겼다(`admin/analytics` 패키지). 한쪽을 고치면 다른 쪽도 같이 고친다.

### 2. 키는 운영 `.env`에, 읽기 전용만

| 환경 변수 | 값 | 권한 |
|---|---|---|
| `POSTHOG_QUERY_API_KEY` | PostHog 개인 API 키 | `query:read`만 |
| `POSTHOG_PROJECT_ID` | 숫자 프로젝트 ID | — |
| `POSTHOG_HOST` | 비우면 `https://eu.posthog.com`, https만 | — |
| `TROVA_QA_DISTINCT_IDS` | QA 기기 distinct_id 쉼표 구분(선택) | — |
| `GRAFANA_PROM_URL` | Grafana Cloud Prometheus 조회 주소(`…/api/prom`), https만 | — |
| `GRAFANA_PROM_USER` | Prometheus 인스턴스 ID(숫자) | — |
| `GRAFANA_PROM_TOKEN` | Cloud Access Policy 토큰 | `metrics:read`만 |

- 삭제용 `POSTHOG_PERSONAL_API_KEY`(ADR 0059, 쓰기 권한 예정)와 지표 보내기용 `APP_METRICS_OTLP_AUTHORIZATION`(쓰기)과 **따로 둔다** —
  관리자 화면 조회 키가 새어도 데이터를 지우거나 지표를 써 넣을 수 없게.
- 값이 비면 그 부분만 `{ ok: false, error: { kind: "missing" } }`, 일부만 있으면 `incomplete`와 빠진 이름. 서버는 정상 기동한다.
- 키는 `AnalyticsKeys`만 들고 있고 응답·로그·예외에 넣지 않는다. 예외 메시지는 "PostHog 응답 401"처럼 상태만, 로그에 남기는 외부 오류
  설명(code·detail)은 키를 `[숨김]`으로 지운 한 줄. 응답 본문도 마지막에 키·토큰·Basic 머리 값을 한 번 더 지운다(이중 안전장치). 테스트로 고정.

### 3. 외부 호출 부담

- 요청당 시간 제한 10초(`ADMIN_ANALYTICS_TIMEOUT_MS`), 넘으면 `network`. Prometheus 쿼리는 비동기로 동시에 보내므로 한 번 조회는 최대 시간 제한 한 번.
- **PostHog 동시 실행 한도**: PostHog 쿼리 API는 프로젝트당 동시 실행 3개(넘으면 PostHog 쪽에서 최대 30초 줄 선 뒤 실행·취소,
  2026-12 공식 문서)라 이 서버도 동시에 3개까지만 보낸다(`POSTHOG_MAX_CONCURRENT_QUERIES`, 기본 3, 대시보드·상태 조회가 같은 자리를
  나눠 씀). 나머지는 서버 안에서 공정 순서로 기다린다. 시간 제한은 실제로 보낸 뒤부터 세어 기다림이 쿼리 시간 제한을 깎지 않는다.
  자리 대기 상한은 한 기간 묶음의 차례 수 × 시간 제한(6개 ÷ 3 = 2차례 → 20초)이고, 보낸 쿼리는 시간 제한 안에 끝나 자리를 돌려주므로
  한 기간 조회는 대기 때문에 실패하지 않는다. 한 기간 조회 전체는 최대 약 2차례 × 시간 제한. 여러 기간이 겹쳐 대기 상한을 넘으면 `network`.
  로컬 trova-admin(§4)이 같은 프로젝트 한도를 함께 쓰므로 동시에 쓰면 PostHog 쪽 대기가 생길 수 있다.
- **`@Async` 규칙의 예외**: 관리자 조회 프록시는 요청 스레드가 외부 응답을 최대 시간 제한만큼 기다린다. 화면이 결과를 바로 보여 주는
  읽기 전용 조회라 작업 대기열로 돌릴 이유가 없고, 아래 캐시가 같은 조회의 반복 대기를 막는다.
- 캐시(`QueryCache`, 기간별·상태별, 모두 단일 JVM 메모리)
  - 성공 60초, 실패·일부 실패 30초. 실패도 캐시해 키가 틀렸거나 외부가 장애일 때 화면을 열 때마다 6·18회를 보내고 10초씩 스레드를
    잡지 않게 한다. 키가 없거나 일부만 있는 설정 오류는 외부를 부르지 않으므로 캐시하지 않는다.
  - `refresh=1`도 마지막 실제 조회가 30초 안이면 캐시를 준다. PostHog 쿼리 API 한도가 시간당 2400회(분당 40회, 2026-12 공식 문서)라
    이 서버만 쓸 때 최악(기간 3개 × 분당 2번 × 6쿼리 + 상태 분당 2번 = 분당 38회)에도 한도 안에 든다. 관리자 웹 토큰이 새도
    프로젝트 시간 한도의 약 95%까지만 쓸 수 있다(로컬 trova-admin을 함께 쓰면 넘을 수 있고, 그때는 429 → `upstream` → 30초 캐시).
  - **보강(#611)**: 위 하한은 성공 캐시에만 둔다. 실패·일부 실패 항목은 `refresh=1`이면 바로 다시 조회한다. 하한이 실패 캐시(30초)와
    같아서 재시작 직후 첫 조회가 실패하면 [다시 연결]·메뉴 재진입(관리자 웹 #16, `refresh=1`)으로도 30초 동안 풀리지 않았다
    (2026-12-04 운영). 예외로 한도 초과(429)로 실패한 항목은 새로 받기여도 30초를 지킨다. 바로 다시 불러도 같은 답이고 한도만 더 쓴다.
    실패 중 연타는 같은 키 합류와 화면의 누른 동안 비활성으로 막는다. 실패가 이어지는 동안 새로 받기마다 6·18회가 나가지만, 그때 외부는
    (429가 아니면) 응답하지 못하는 상태이고 관리자 분당 한도(120회) 안이다.
  - 같은 키의 동시 요청은 한 번만 조회(합류). 합류 등록 뒤 캐시를 한 번 더 확인해 경합으로 두 번 조회하지 않는다. 상태 조회 2개도 같다.
  - 사용자 지표는 실패하면 마지막 성공 값(완전한 성공만 저장)을 같이 준다(서버·AI는 trova-admin처럼 주지 않음).
  - 429에 `Retry-After`를 따로 따르지 않는다. 실패 30초 캐시와 새로 받기 하한이 같은 역할을 한다. 개인 API 키의 시간당 읽기 예산을
    다 쓰면 `Retry-After`가 최대 1시간까지 오는데, 그동안 30초마다 429를 받을 뿐이다. 로그 한 줄에 `upstream · 429`로 상태가 남아 한도 초과를 구분할 수 있다.
- 외부 응답 본문은 1MiB까지만 받고 넘으면 `upstream`(정상 응답은 쿼리마다 LIMIT가 있어 수 KiB, 작은 힙에서 큰 배열 할당을 줄이려고).
  `HttpClient`가 예외를 한 번 더 감싸도 원인 사슬 전체에서 찾는다(실제 `HttpClient` + JDK 내장 서버 테스트로 확인). 응답 처리 콜백은 HttpClient에 준 고정 실행기(데몬 2개)에서 돈다.
- 변환 중 예외(예상 밖 날짜 모양 등)는 500 대신 `upstream`(사용자 지표는 마지막 성공 값과 함께). 연결 실패 로그에는 원인 예외 클래스 이름만
  남긴다(메시지는 키가 섞일 수 있어 넣지 않음).
- 한 번 조회에 PostHog 6회(동시 3개씩)·Prometheus 18회. 관리자 요청에서만 부르고 예약 작업은 없다. 0.125 CPU 운영 서버에서 일은 대부분 기다림이고,
  관리자 분당 한도(120회)와 위 캐시 안에서만 일어난다.

### 4. 로컬 관리자와의 관계

- 로컬 관리자는 그대로 둔다(맥에서 개인 키로, 화면 개발·확인용). 관리자 웹이 같은 계약으로 운영 서버를 부른다.
- 응답 형식을 바꿀 때는 trova-admin `shared/types.ts`, 이 서버(`AnalyticsResponses`), 관리자 웹을 함께 바꾼다.

## 고른 이유와 버린 것

- 키를 Cloudflare Worker 비밀 값에 두고 Worker가 조회: 관리자 인증을 Worker에서 다시 만들어야 하고(지금 인증은 백엔드 JWT), 배포할
  곳이 하나 늘어난다. 버림.
- 지표를 서버 DB에 주기적으로 모아 두기: 예약 작업이 0.125 CPU를 계속 쓰고 PostHog 무료 한도를 소모한다. 화면을 열 때만 조회한다.

## 결과

- 운영 서버에 읽기 전용 외부 키 3개(PostHog·Grafana)가 늘어난다. 관리자 웹 토큰이 새면 이 지표도 1시간 동안 읽힌다(ADR 0068 로그아웃으로 즉시 끊음).
  그동안에도 외부 조회 수는 §3의 새로 받기 하한에 묶인다.
- 새로 받기를 눌러도 마지막 성공 조회 30초 안이면 같은 값(`cached: true`)이 나온다. 실패였다면 새로 받기가 바로 다시 조회하므로
  장애가 풀린 것이 바로 보인다(429는 최대 30초 늦게, #611).

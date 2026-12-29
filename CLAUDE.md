# Trova Backend

인스타/유튜브 여행 영상 링크를 받아 AI로 장소 정보를 자동 추출하고
지도에 정리해주는 서비스의 백엔드입니다.

## 기술 스택

- Spring Boot (Java)
- DB: Supabase(Postgres), JPA/Hibernate
- 배포 목표: Oracle Cloud Free Tier + k3s (지금은 로컬 개발 단계). 단, Always Free
  Ampere A1 스펙이 2026-06부터 2 OCPU/12GB로 축소됨(기존 4 OCPU/24GB 기준 계획은 재검토 필요)
- LLM(장소 추출): Gemini API 무료 티어 (Gemini 3.5 Flash 또는 Flash-Lite — 2.5 Flash-Lite는 2026-08 기준 신규 사용자에게 제공 종료됨)
- Java 쪽 Gemini 호출: Spring AI 2(google-genai) `ChatModel` — 재시도는 우리 코드 한 곳에서만, 라이브러리 기본 재시도는 끈다(docs/adr/0020)
- STT: Gemini API에 오디오 파일을 직접 입력 (별도 Whisper 셀프호스팅 안 함 — 2026-08-20 결정, 아래 참고)
- 지오코딩: 카카오 로컬 API (무료 쿼터: 일 10만 / 월 300만 건)
- 영상 다운로드: yt-dlp

STT 방식 결정 배경(Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력)은 docs/adr/0004 참고.

## 비용 원칙 (중요)

이 프로젝트는 **API 비용을 최대한 0원으로 유지**하는 게 목표입니다.
- 유료 API(OpenAI Whisper API, Claude API 등)를 기본값으로 제안하지 말 것
- 새로운 외부 서비스를 추가로 제안할 때는 무료 티어 존재 여부를 먼저 확인하고 알려줄 것
- 무료 티어의 요청 제한(rate limit)을 코드에 반영할 것 (재시도 로직, 백오프 등)

## 개발 순서 (반드시 이 순서를 지킬 것)

1. **파이프라인 검증 먼저**: API 서버 코드를 짜기 전에, 로컬 스크립트로
   URL → 오디오/자막 추출 → STT → 장소 추출 흐름이 실제로 동작하고
   정확도가 쓸만한지 20~30개 샘플로 검증한다.
2. 검증되면 Spring Boot API로 옮긴다.
3. k3s 배포는 API가 로컬에서 안정적으로 동작한 이후에 진행한다.

## API 설계 원칙

- 외부 API 호출(Gemini, 카카오, yt-dlp 등)이 포함된 처리는 반드시 비동기(`@Async`)로 처리
- 영상 분석 시작은 `ShareJobQueue.enqueue`로만 넣는다(직접 `process()` 호출 금지). 일정 초안(자동·직접)은 `DraftJobQueue.enqueue`, 일정 재구성은 `ReplanJobQueue.enqueue`로(#390, #396). 코드 기본 `async`, 운영은 `APP_QUEUE_TYPE=kafka`(Aiven 무료, 브로커 실패 시 async로 넘김) — 브로커를 운영 서버에 같이 띄우지 않는다(docs/adr/0021). 저장됐지만 대기열에 없는 작업은 `StuckJobRequeueService`가 한 번 다시 보내므로, 처리(`processNow`)는 같은 작업을 두 번 받아도 한 번만 돌아야 한다(docs/adr/0043)
- 다른 사용자가 같은 영상(`VideoKey`)을 공유하면 분석은 한 번만: 진행 중이면 합류(슬롯을 잡지 않고 원본이 끝나면 다시 대기열로, 원본의 결정적 실패는 같은 문구로 실패·일시적 실패는 직접 분석), 성공 결과는 `video_analysis_results`에서 7일 재사용. 재사용은 파이프라인 출력(공개 정보)만, 사용자 장소·메모를 복사하지 않는다. 재사용 작업도 공유 한도 1개를 쓴다([ADR 0067](docs/adr/0067-shared-video-analysis-reuse.md))
- 일정 재구성의 새 접수는 기존 장소 요청 한도에 포함하고, 같은 여행의 동시 접수는 단일 JVM에서 직렬화한다(기존 작업 재사용은 차감하지 않음, docs/adr/0025).
- 같은 장소의 상세/요약/전화 조회는 `PlaceReviewService`에서 진행 중 작업을 공유한다. 단일 JVM 범위이며 실패 후 독립 재시도는 허용한다(docs/adr/0027).
- 메모리·CPU를 크게 쓰는 요청 경로(지금은 장소 사진 새 검색)는 `HeavyWorkLimiter`로 동시 처리 수를 제한하고, 넘치면 짧게(밀리초) 기다린 뒤 503 + `Retry-After`로 바로 거절한다. 자리를 받은 새 검색은 전용 실행기에서 돌고, 요청은 `request-wait-ms`(2초)까지만 기다린 뒤 503 + 짧은 `Retry-After`를 받는다(#603). 거절한 사진 검색은 상한 있는 대기열(`PhotoBackfillQueue`)이 같은 자리·한도 안에서 뒤에서 해 둔다. 외부 이미지는 디코딩 배열이 Humongous(512KiB)가 되지 않게 줄여 읽는다([ADR 0066](docs/adr/0066-heavy-path-concurrency-limit.md)).
- `/api/**` 요청은 `ApiAdmissionFilter`가 동시에 8개만 처리하고, 넘치면 먼저 온 순서로 최대 10초(대기 100개까지) 기다린 뒤 503 + `Retry-After`(`SERVER_BUSY`)로 거절한다. SSE·장소 사진·외부 API를 기다리는 경로(목록 `ApiAdmissionFilter.UNLIMITED`)는 묶지 않는다. 빈 시간 추천은 이 8개 중 최대 3개(칸)만 쓰고, 칸을 먼저 잡은 뒤 공용 자리를 잡으므로 합은 8을 넘지 않는다. 그 Google 검색은 실행기 8개·줄 16개·요청당 기다림 8초 상한이고, 넘치면 그 빈 시간은 빈 후보다([ADR 0075](docs/adr/0075-gap-recommendation-crowd.md)). 위치는 보안 체인 안 CORS 뒤(IP 한도 뒤, 인증 앞). 단일 JVM 범위([ADR 0070](docs/adr/0070-api-admission-limit.md)).
- Gemini를 새로 부르는 부가 기능은 `GeminiDailyBudget.tryReserveExtra`로 먼저 잡고(몫이 없으면 부르지 않음), 파이썬 자식 프로세스로 부르면 예상 호출 수를 잡은 뒤 `ApiCallLogService.recordExtraFromStderr`로 실제 시도 수와 맞춘다. 임베딩은 `tryReserveEmbedding`(문장 수), 영상 분석은 시작 전에 `analysisHasRoom`을 본다. 사용량 줄은 바깥 트랜잭션과 따로 커밋되고, 바깥 트랜잭션 안에서는 연결을 더 빌리지 않고 메모리에 잡은 뒤 끝나고 쓴다(`UsageCounter`). Google Places 호출은 `GooglePlacesApiClientImpl`을 거쳐 월 상한(`GooglePlacesMonthlyCap`)에 센다. 사용자 요청 단위 상한은 `AiUsageLimits`(429 + 안내 문장)([ADR 0079](docs/adr/0079-ai-google-quota-guard.md)).
- 사용자 ID만 필요한 자주 불리는 조회 API는 `CurrentUserService.resolveUserId`로 사용자 존재를 메모리(`KnownUsers`)에서 확인한다. 단일 JVM 범위, 탈퇴 커밋 뒤 제거(docs/adr/0036).
- 장소·북마크·여행 목록은 단일 JVM에서 사용자별로 20초간 재사용한다. 목록에 영향을 주는 쓰기는 Spring 트랜잭션에서 처리하고, 벌크 SQL도 성공 커밋 시 해당 목록을 무효화한다([ADR 0062](docs/adr/0062-user-list-cache.md)).
- 관리자 API 조치는 `AdminActionService`를 통해 DB 변경과 실행 감사를 함께 커밋한다. 재실행 큐 전달과 정지 목록 반영은 커밋 뒤에 한다(docs/adr/0026).
- 엔드포인트 목록은 코드(`controller` 패키지)가 기준이다 — 여기에 따로 적지 않는다.
  시작할 때의 핵심 흐름: `POST /api/shares`(URL 제출, 비동기 시작) → `GET /api/places/pending`(폴링) → `GET /api/places`
- API 문서는 springdoc이 컨트롤러에서 자동으로 만든다. 로컬에서 `API_DOCS_ENABLED=true`로 켜고 `/swagger-ui.html`, 운영 서버는 꺼 둔다(docs/adr/0010)

## Entity

- `User` (provider, providerUserId)
- `SavedPlace` (sourceUrl, sourcePlatform, placeName, region, latitude, longitude, status)
- `ProcessingJob` (savedPlaceId, errorMessage, retryCount)

## 코드 스타일

지금 레포가 실제로 쓰는 방식을 따른다(근거·집계는 docs/adr/0009).
- 들여쓰기 4칸, 생성자 주입(필드 `@Autowired`는 테스트에서만), Lombok 쓰지 않음, 요청·응답은 `record`
- 패키지: 기본 `controller` / `service` / `entity` / `repository`, 기능이 커지면 기능 패키지(`pipeline`, `planner`, `replan` 등)
- 외부 API 연동 로직은 반드시 별도 Service 클래스로 분리 (테스트 용이성)
- 테스트 이름은 한글 문장(`void 승인하면_...()`)
- 새 코드에서는 와일드카드 import(`*`)와 `var`를 쓰지 않는다(기존 코드는 그 파일을 고칠 때만 정리)
- Google Style 일괄 포맷 전환은 열린 브랜치가 머지된 뒤 별도 PR로만 검토
- 커밋 전 실행할 것: `./gradlew build`

## 결정과 기록 (어디에 무엇을 쓰나)

- `docs/adr/` — 무엇을 왜 정했나(결정 기록). 기존 ADR과 부딪히는 변경은 하기 전에 사용자에게 결정을 바꿀지 먼저 묻는다.
  새 방향·정책·구조를 정하면 ADR을 추가하고 `docs/adr/README.md` 목록을 갱신한다.
- `docs/experience-notes.md` — 작업 하나에서 무엇을 했고 무엇을 확인했나(PR이 끝날 때).
- `docs/superpowers/specs`, `plans` — 기능 하나의 설계와 구현 순서(만들기 전).
- 이 파일 — 지켜야 할 규칙 요약만. 결정의 배경은 ADR에 두고 여기서는 링크한다.

## 워크트리에서 작업할 때 (오르카 포함)

작업 하나 = 이슈 하나 = 워크트리 하나. 오르카는 `~/orca/workspaces/<프로젝트>/<이름>`에 워크트리를 만든다.
- 시작할 때: `git branch --show-current`로 브랜치를 보고, 규칙(`타입/#이슈번호-내용`)과 다르면 이슈를 만들고
  `git branch -m`으로 이름을 바꾼 뒤 시작한다. 새 세션이면 메모리의 인계 메모와 `docs/adr/`부터 본다.
- 루트 `.env`는 워크트리에 자동 복사하지 않는다(운영 DB 오접속 방지, docs/adr/0023). 서버 실행이 필요하면 개발 DB용 환경을 명시적으로 준비하고 대상 DB를 확인한다. 운영 설정이 필요한 도구는 지정된 운영 환경 파일을 명시적으로 읽는다.
- `pipeline-test/.env`는 `.worktreeinclude`로 복사된다. 없으면 확인된 로컬 서버의 환경에서 키를 준비한다(외부로 보내지 않음).
- devflow `ship.sh start`·`merge`는 쓰지 않는다(워크트리를 직접 만들고 지워서 오르카 작업이 깨진다).
  PR은 `ship.sh pr` 또는 `gh pr create`, 머지는 `gh pr merge --squash`, 워크트리 정리는 오르카에서 작업을 닫아서 한다.
- 하나뿐인 자원은 한 작업에서만 쓴다: 로컬 서버(8080, `.claude/worktrees/local-server`에서만 실행), QA 시뮬레이터(QA SE),
  개발 DB의 테스트 계정, Gemini 하루 한도. QA·측정·배포는 동시에 돌리지 않는다(qaflow가 테스트 데이터를 지우고 되돌림).
- 메인 체크아웃(`pipeline-test` 작업 중)에서는 직접 작업하지 않는다.

## AI 도구(MCP)

레포 `.mcp.json`에 등록한 MCP만 쓴다(근거 docs/adr/0011).
- Context7: Spring Boot 4·springdoc·Expo 57처럼 버전에 따라 API가 바뀌는 라이브러리를 쓸 때, 코드를 쓰기 전에 지금 버전의 문서를 조회한다.
  무료 한도가 월 1,000회(넘으면 차단)라 이미 아는 API나 레포 코드로 확인되는 것에는 쓰지 않는다. 처음 한 번 `/mcp`에서 로그인(OAuth)한다.
- MCP를 새로 넣을 때는 무료 여부를 먼저 확인하고 ADR을 남긴다. 도구 설명이 매 세션 컨텍스트를 차지하므로 실제로 쓰는 것만 둔다.

## 하지 말 것

- 유료 API를 기본 옵션으로 코드에 하드코딩하지 말 것
- 아직 검증 안 된 파이프라인 위에 바로 Spring Boot 구조부터 짜지 말 것
- 프론트엔드(웹/모바일) 코드는 이 레포에 포함하지 않음 — 별도 레포

## Git 컨벤션 (예외 없이 항상 적용)

- 브랜치명: `타입/#이슈번호-내용` (예: `feat/#12-map-api`)
- 커밋 메시지: `타입: 작업 내용` 형식만 사용. 타입은 feat/fix/docs/style/refactor/chore/perf/test 중 하나.
  - `git commit -m "타입: 내용"` 형식으로만 작성 — 그 외 어떤 텍스트도 붙이지 않는다.
  - **커밋에 AI 관련 서명/트레일러를 절대 추가하지 않는다**: "Generated with Claude Code", "Co-Authored-By: Claude" 등의 문구나 🤖 이모지 금지. 커밋 작성자는 오직 사용자로만 표시되어야 한다.
- PR 본문에 `Closes #이슈번호` 포함

## Interactive Recommendations

작업 완료 또는 결정이 필요한 시점에는 관련 다음 행동을 2~4개 번호로 제안한다. 권장 항목에는 `(Recommended)`를 표시하고 각 항목을 짧게 설명한다. 사용자는 번호만 답할 수 있다. 제안한 다음 행동은 사용자가 선택하기 전에는 실행하지 않는다. 이미 승인된 현재 작업에 필요한 구현·검증은 끝까지 진행한다.

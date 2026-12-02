<div align="center">

# Trova Backend

인스타그램, 유튜브 여행 영상 링크를 공유하면 영상에 나온 장소를 뽑아 지도와 여행 일정으로 정리해 주는 서비스의 백엔드

![Java](https://img.shields.io/badge/Java-21-007396?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-pgvector-4169E1?logo=postgresql&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-optional-231F20?logo=apachekafka&logoColor=white)
![Gemini](https://img.shields.io/badge/Gemini-free%20tier-8E75B2?logo=googlegemini&logoColor=white)

</div>

1GB 메모리 무료 서버 한 대에서 **API 비용 0원**([ADR 0002](docs/adr/0002-cost-zero-free-tiers.md))으로 운영한다. 성능에 관한 결정은 측정 기록과 원본을 레포에 남기고 링크했다.

1. 영상 링크 → Gemini 장소 추출 → 카카오 지오코딩 → 지도, 일정까지 비동기로 처리하는 Spring Boot 백엔드다.
2. 운영 서버에서 유튜브 봇 차단을 우회했고(쇼츠 25개 중 22개 성공), 여행 상세 평균 응답을 267 → 105ms(운영, 요청당 SQL 5→2회)로 줄였다.
3. 결정은 ADR 65건, 측정은 원본 파일까지 레포에 남겼다.

**목차**: [핵심 숫자](#핵심-숫자) | [주요 기능](#주요-기능) | [기술 스택](#기술-스택) | [아키텍처](#아키텍처) | [설계 결정](#설계-결정) | [테스트와 품질](#테스트와-품질) | [AI 활용 개발 방식](#ai-활용-개발-방식) | [로컬 실행](#로컬-실행) | [배운 점](#배운-점) | [다음 개선](#다음-개선)

## 핵심 숫자

두 줄 모두 **실제 운영 서버**에서 잰 값이다. 자세한 조건은 표 아래와 근거 문서에 있다.

| 무엇을 | 기존 → 개선 | 조건 | 근거 |
|---|---|---|---|
| 유튜브 영상 분석 성공 | 기존: 3개 시도, 모두 실패(봇 차단 등) → 새 방식: 25개 중 22개 성공 | 운영 서버, 같은 쇼츠 샘플(기존 3개 / 새 25개) | [2026-09-30 측정](docs/benchmarks/2026-09-30-youtube-direct-gemini.md) |
| 여행 상세 API 평균 응답 | 267 → 105ms | 운영 서버, 배포 전후 각 약 20분 QA 계정 2개 수동 조회, 35 → 42건(추정치) | [P4 운영 전후](docs/monitoring/2026-11-19-p4-metrics/README.md) |

<details>
<summary>측정 조건 자세히</summary>

- 유튜브: 기존 방식은 yt-dlp 다운로드, 새 방식은 Gemini에 유튜브 링크를 직접 넣는 방식이다. 원문 표기는 "3/3 봇 차단, 1개는 삭제된 영상"이다. 새 방식의 실패 3개(삭제 2, 비공개 1)는 두 방식 모두, 로컬과 운영 모두에서 실패했다.
- 여행 상세: 부하 시험이 아니고, 같은 여행과 장소 수를 통제한 실험도 아니다. 건수는 Grafana `increase` 집계를 반올림한 추정치다. 같은 배포에서 요청당 SQL은 운영 지표로 2개다(바꾸기 전 5개는 로컬 테스트 값).

</details>

그 밖의 측정(인덱스 격리 실험, 빈 시간 추천, 운영 한계, GC)은 [docs/monitoring/](docs/monitoring/)과 [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md)에 있다.

## 주요 기능

영상 하나를 공유하면 장소 저장부터 일정 초안까지 서버가 뒤에서 이어서 처리한다.

| 기능 | 설명 |
|---|---|
| 영상에서 장소 자동 추출 | 자막, 오디오, 화면(프레임)을 Gemini에 넣어 장소를 찾고, 카카오 로컬 API로 좌표를 붙인다(비동기 대기열) |
| 자동 일정 초안 | 저장한 장소로 동선을 고려한 초안을 만들고, 사용자가 승인해야 반영한다([ADR 0008](docs/adr/0008-auto-draft-needs-approval.md)) |
| 일정 재구성, 대안 찾기 | 빈 시간 장소 추천, 비슷한 장소 대안(pgvector 임베딩 + 개인화 점수), 말로 일정 바꾸기 |
| 함께 편집 | 공유 링크로 여행 복사와 멤버 편집, SSE로 실시간 전달([ADR 0046](docs/adr/0046-trip-share-link.md), [0054](docs/adr/0054-trip-change-stream.md)) |
| 운영 도구 | 관리자 조치와 감사 기록을 한 트랜잭션으로 묶음([ADR 0026](docs/adr/0026-admin-action-atomic-audit.md)), 사용자별 무료 한도 |

<!-- 화면 이미지 자리: docs/readme/ 에 앱 화면 3~4장(공유 → 장소 목록 → 지도 → 일정)을 넣는다 -->
앱(Android, PWA): _스토어 링크 자리_. 프론트엔드와 앱은 별도 레포다.

## 기술 스택

무료 티어가 있는 것만 골랐다.

| 영역 | 사용 |
|---|---|
| 언어, 프레임워크 | Java 21, Spring Boot 4.1, Spring Security(OAuth2 Google, 카카오 + JWT), JPA/Hibernate, Python(분석 파이프라인) |
| DB | Supabase PostgreSQL + pgvector, Caffeine(단일 JVM 캐시) |
| 메시징 | Kafka(Aiven 무료, 브로커 실패 시 서버 안 대기열로 넘김, [ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md)), SSE |
| AI | Gemini API 무료 티어(Spring AI 2 `google-genai`), LangGraph4j, yt-dlp, ffmpeg |
| 외부 API | 카카오 로컬(지오코딩), Google Places(장소 추천, 사진) |
| 인프라, 관측 | Oracle Cloud E2.1.Micro(1GB, Always Free) + systemd, Caddy([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md)), Micrometer → OTLP → Grafana Cloud([ADR 0039](docs/adr/0039-direct-otlp-metrics-and-external-health-check.md)), k6 |
| 테스트 | JUnit 5, H2, Testcontainers(PostgreSQL 17 + pgvector) |

## 아키텍처

서버 바깥 구성, 서버 안쪽 계층, 영상 분석 요청 하나의 흐름 순서로 그렸다.

### 시스템 구성

```mermaid
flowchart LR
    App["앱 (Android, PWA)"] -->|HTTPS| Caddy["Caddy"]

    subgraph Server["Oracle E2.1.Micro (RAM 1GB, Always Free)"]
        Caddy --> API["Spring Boot API<br/>(java -Xmx144m, systemd)"]
        API -->|작업 실행| Py["Python 분석 파이프라인<br/>(yt-dlp, ffmpeg)"]
    end

    API -->|JPA, JDBC| DB[("Supabase PostgreSQL<br/>+ pgvector")]
    API <-->|작업 대기열| Kafka[["Kafka (Aiven 무료, 선택)<br/>실패 시 서버 안 대기열"]]
    Py --> Gemini["Gemini API<br/>(장소 추출, STT)"]
    API --> Gemini
    API --> Ext["카카오 로컬<br/>Google Places"]
    API -->|SSE| App
    API -->|OTLP 지표| Grafana["Grafana Cloud<br/>(대시보드, 경보)"]
```

서버 한 대에 API와 Python 파이프라인만 올리고, DB와 Kafka와 관측은 바깥 무료 서비스에 맡겼다. 1GB 메모리에 브로커까지 띄울 여유가 없어서다([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md), [0021](docs/adr/0021-share-job-queue-kafka-optional.md)). PWA 정적 파일도 같은 Caddy가 내준다([ADR 0044](docs/adr/0044-pwa-static-on-oracle-caddy.md)).

### 서버 내부 구조

```mermaid
flowchart TB
    Req["앱 요청"] --> Filters

    subgraph Common["공통 (security, config)"]
        direction LR
        Filters["IpRateLimitFilter<br/>JwtAuthenticationFilter<br/>ShareKeyAuthenticationFilter"]
        Quota["DailyQuotaService<br/>사용자별 무료 한도"]
        Cache["KnownUsers, UserListReads<br/>단일 JVM 캐시"]
        Metrics["RequestDbQueryMetrics<br/>OtlpMetricsConfig"]
    end

    subgraph Web["요청 계층 (controller, events)"]
        direction LR
        C1["SharesController<br/>PlacesController"]
        C2["TripController<br/>TripDraftController<br/>TripReplanController"]
        C3["RecommendationController<br/>ConversationController<br/>PlacePhotoController"]
        C4["TripEventsController (SSE)<br/>AuthController<br/>Admin*Controller"]
    end

    subgraph Svc["서비스 계층 (기능 패키지)"]
        direction LR
        S1["service<br/>여행, 장소, 공유 처리"]
        S2["queue<br/>Share, Draft, Replan 대기열"]
        S3["pipeline<br/>Python 실행, 결과 파싱"]
        S4["planner, replan<br/>일정 초안, 재구성 (LangGraph4j)"]
        S5["recommendation<br/>빈 시간 추천, 대안 찾기"]
        S6["conversation<br/>말로 일정 바꾸기"]
        S7["photo<br/>장소 사진"]
        S8["events<br/>같이 고치기 SSE"]
        S9["push<br/>웹 푸시, Expo 푸시"]
        S10["admin<br/>관리자 조치, 감사 기록"]
    end

    subgraph Clients["외부 API 연동 (별도 클래스)"]
        direction LR
        E1["geocoding<br/>KakaoLocalApiClient"]
        E2["embedding<br/>GeminiEmbeddingClient"]
        E3["GooglePlacesApiClient<br/>GooglePlacePhotoClient"]
        E4["weather, congestion<br/>날씨, 혼잡도"]
    end

    subgraph Repo["저장소 계층 (repository)"]
        direction LR
        R1["Spring Data JPA<br/>SavedPlaceRepository, TripRepository 등"]
        R2["JDBC<br/>PlaceEmbeddingJdbcRepository (pgvector)<br/>ApiCallLogJdbcRepository"]
    end

    Filters --> Web
    Web --> Svc
    Svc --> Clients
    Svc --> Repo
    Repo --> DB[("PostgreSQL + pgvector")]
```

패키지는 `controller`, `service`, `repository`, `entity`를 기본으로 두고, 기능이 커지면 `pipeline`, `planner`, `replan` 같은 기능 패키지로 뺐다([ADR 0009](docs/adr/0009-code-style-as-is.md)). 외부 API 호출은 모두 별도 클라이언트 클래스로 분리해 테스트에서 가짜로 바꿀 수 있게 했다. 사용자 확인과 목록은 단일 JVM 메모리에서 재사용해 작은 서버의 DB 왕복을 줄였다([ADR 0036](docs/adr/0036-known-users-id-cache.md), [0062](docs/adr/0062-user-list-cache.md)).

### 영상 분석 요청 흐름

```mermaid
sequenceDiagram
    autonumber
    participant App as 앱
    participant SC as SharesController
    participant Q as ShareJobQueue
    participant PES as PlaceExtractionService
    participant PR as PipelineRunner
    participant Py as run_pipeline.py
    participant G as Gemini
    participant K as KakaoGeocodingService
    participant LC as ProcessingJobLifecycleService
    participant DB as PostgreSQL
    participant PC as PlacesController
    participant AD as AutoDraftService

    App->>SC: POST /api/shares
    SC->>SC: DailyQuotaService.checkShare
    SC->>DB: ProcessingJob 저장 (PENDING)
    SC->>Q: enqueue(jobId)
    SC-->>App: 202 Accepted (jobId)
    Q->>PES: process (async) 또는 ShareJobListener.processNow (Kafka)
    PES->>PR: run(sourceUrl)
    PR->>Py: python3 run_pipeline.py
    Py->>G: 자막, 오디오, 프레임 (유튜브는 링크 그대로)
    G-->>Py: 장소 후보
    Py-->>PR: 진행 상황, 결과 JSON
    PES->>K: searchCandidates (장소마다 병렬)
    PES->>LC: completeAnalysis
    LC->>DB: SavedPlace 저장, 작업 완료
    loop 분석이 끝날 때까지
        App->>PC: GET /api/places/pending
        PC-->>App: 단계, 찾은 장소 이름
    end
    PES->>AD: startFor(jobId)
    AD->>AD: DraftJobQueue.enqueue
    Note over App,PES: 초안이 끝나면 TripPlannerService가 TripDraftReadyEvent를 내고 PushEventListener가 앱에 푸시
```

요청은 작업을 저장하고 대기열에 넣은 뒤 바로 202로 응답한다. 분석은 Gemini 무료 한도와 서버 CPU를 고려해 정해진 수만큼만 동시에 돌리고, 진행 중에는 찾은 장소 이름을 `FoundPlaceNameStore`에 올려 폴링 응답에 보여 준다. 저장됐지만 대기열에 없는 작업은 `StuckJobRequeueService`가 다시 보내고, 같은 작업을 두 번 받아도 한 번만 처리한다([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md), [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md), [0020](docs/adr/0020-spring-ai-for-gemini-calls.md)).

## 설계 결정

결정은 모두 ADR로 남겼고, 전체 목록은 [docs/adr/README.md](docs/adr/README.md)(65건)에 있다.

<details>
<summary>대표 ADR 6건</summary>

| ADR | 결정 | 한 줄 이유 |
|---|---|---|
| [0004](docs/adr/0004-stt-gemini-audio.md) | STT는 Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력 | 작은 서버 자원을 API와 다투지 않고, 호출 한 번으로 STT와 장소 추출 |
| [0005](docs/adr/0005-deploy-e2-micro-systemd.md) | Oracle E2.1.Micro + systemd, k3s 보류 | 무료 A1 용량을 두 달 가까이 못 얻음. 1GB에선 단일 JAR + systemd로 충분 |
| [0020](docs/adr/0020-spring-ai-for-gemini-calls.md) | Gemini 재시도는 우리 코드 한 곳에서만 | 라이브러리 재시도가 겹쳐 한 요청이 최대 15번 호출될 수 있었음. 무료 하루 한도 보호 |
| [0021](docs/adr/0021-share-job-queue-kafka-optional.md) | 교체 가능한 대기열, 운영은 무료 Kafka | 브로커를 1GB 서버에 띄우지 않음 |
| [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md) | 저장됐지만 대기열에 없는 작업을 다시 보내기 | 저장과 전달 사이 유실 방지, 두 번 받아도 한 번만 실행 |
| [0040](docs/adr/0040-prod-heap-cap-144m.md) | 운영 java 힙 상한을 낮춤 | 영상 분석과 조회가 겹칠 때 힙이 커지며 서버 전체 메모리 부족으로 번지는 것으로 보여(추정) 힙 확장 폭을 막음 |

</details>

## 테스트와 품질

테스트로 SQL 횟수와 응답 모양까지 고정해 두고, 파이프라인은 정답 세트로 따로 잰다.

- 테스트: JUnit 1,680개 중 1,667개 통과, 조건부 13개 건너뜀, **실패 0**(2026-11-28, WSL Ubuntu, JDK 21 전체 빌드 기록). 요청당 SQL 수(Hibernate Statistics), 바꾸기 전후 JSON 동일성, pgvector SQL(Testcontainers 실제 PostgreSQL)을 테스트로 고정했다.
- 파이프라인 정확도: [eval/](eval/README.md)의 정답 세트로 장소 추출과 일정 품질을 잰다([ADR 0022](docs/adr/0022-pipeline-regression-eval-evalflow.md)).
- 운영 측정 규칙: 2026-11-04부터 운영의 약한 고정 부하 측정은 자동 중단 기준(응답 2초, 오류 1%, 메모리)으로만 하고, 극한은 격리 복제에서 잰다([면접 노트](docs/interview/capacity-qa.md)).
- CI: GitHub Actions는 아직 없다. 커밋 전에 `./gradlew build`를 로컬에서 돌린다.

## AI 활용 개발 방식

구현은 AI 코딩 에이전트(Claude Code, Codex)가 하고, 구현과 다른 세션이나 모델이 리뷰하며, 측정 숫자는 원본과 대조한다.

- 역할 나누기와 리뷰: 매니저 에이전트가 작업을 이슈와 워크트리 단위로 나눠 지시한다. 결과는 정확성, 테스트, 보안, 규칙 네 관점 리뷰(reviewflow)와 빌드로 확인한다([Codex 작업 목록](docs/codex-tasks/README.md)).
- 교차 리뷰 예: H2에서는 pgvector 점수가 0으로 떨어져 틀린 SQL도 테스트를 통과한다는 지적을 다른 모델에게서 받고 Testcontainers 비교를 추가했다([면접 노트](docs/interview/capacity-qa.md)). 정답 세트는 Gemini와 GPT가 같이 낸 장소만 후보로 두고 사람이 판정한다([ADR 0045](docs/adr/0045-answers-from-cross-check.md)).
- 자동화: 배포(빌드, 해시 비교, 백업, 재시작, 확인, [experience-notes](docs/experience-notes.md)), 성능 비교([docs/bench/](docs/bench/)), 격리 부하 측정([메모리 아끼기 0단계](docs/memory-diet/00-baseline/README.md))을 스크립트로 반복한다. **운영 배포는 사람이 승인한다.**

## 로컬 실행

JDK 21, Python 3, yt-dlp와 ffmpeg, pgvector 확장을 켠 PostgreSQL이 있으면 돌릴 수 있다.

<details>
<summary>환경 변수와 실행 명령</summary>

비밀값은 환경 변수로만 넣는다.

```bash
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/trova
export SPRING_DATASOURCE_USERNAME=...  SPRING_DATASOURCE_PASSWORD=...
export JWT_SECRET=...  GEMINI_API_KEY=...  KAKAO_REST_API_KEY=...  GOOGLE_PLACES_API_KEY=...
export GOOGLE_CLIENT_ID=...  GOOGLE_CLIENT_SECRET=...  KAKAO_CLIENT_ID=...  KAKAO_CLIENT_SECRET=...
export API_DOCS_ENABLED=true   # /swagger-ui.html

./gradlew build && ./gradlew bootRun
```

대기열 기본값은 서버 안 대기열이라 Kafka 없이 실행된다. 분석 파이프라인만 돌려 보려면 [pipeline-test/](pipeline-test/)를 본다.

</details>

## 배운 점

숫자를 믿을 수 있게 남기는 방법을 가장 많이 배웠다.

- 숫자에는 조건을 붙인다. 장소 목록 인덱스는 격리 실험(앱과 DB 각 1 CPU, 합성 16만 행, 인덱스 없음, 있음, 있음, 없음 순서로 번갈아 잰 ABBA 방식)에서 p95(느린 쪽 5% 경계 응답 시간) 2,793 → 56.8ms였지만, 운영(277행)에서는 차이가 없었다([격리 실험](docs/monitoring/2026-11-02-index-abba.md), [운영 전후](docs/monitoring/2026-11-04-prod-index.md)).
- 표본 수를 같이 적는다. 운영 표본 약 7.7건으로 "여행 상세는 변화 없음"이라 판단했다가, 30건으로 다시 재서 352 → 259ms 개선을 확인했다([1단계](docs/monitoring/2026-11-18-perf-phase1/README.md)).
- 비싼 해결 전에 설정과 횟수를 본다. GC 종류, 스왑, 힙 상한, DB 왕복 횟수처럼 되돌리기 쉬운 것부터 바꿨다.
- 실패와 정정도 남긴다. "예열이 원인"이라던 틀린 판단([ADR 0040](docs/adr/0040-prod-heap-cap-144m.md))과 실패한 측정 회차도 기록에 둔다.

## 다음 개선

지금은 서버 메모리를 줄이는 작업을 하고 있다.

- 서버 메모리 아끼기(진행 중, [시리즈 목차](docs/memory-diet/README.md)): 0단계 격리 복제(앱 0.125 CPU, 가짜 외부 API)에서 `MALLOC_ARENA_MAX=2`로 java RSS(프로세스가 실제 차지한 메모리) 631 → 491MiB, 사진과 영상 분석이 섞인 부하는 가상 사용자(VU) 3~10명에서 8회 중 7회 java 종료. 운영 효과는 아직 확인하지 않았다([0단계](docs/memory-diet/00-baseline/README.md)).
- 격리 부하 테스트에서 나온 경로별 개선안: [개선안](docs/monitoring/2026-11-25-load-test/improvements.md)
- GitHub Actions로 `./gradlew build` 자동 실행

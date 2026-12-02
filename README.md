<img src="docs/readme/banner.png" alt="Trova: 여행 영상 링크 하나로 장소와 일정까지" width="100%" />

# ✈️ Trova Backend

> 인스타그램, 유튜브 여행 영상 링크를 공유하면 영상에 나온 장소를 찾아 지도와 여행 일정으로 정리해 주는 서비스의 백엔드

[소개 사이트](https://trovapp.github.io/start/) · 앱(Android 앱, PWA. 아이폰은 PWA로 제공)과 프론트엔드는 별도 레포

## 📱 앱 화면

| <img src="docs/readme/screens/home.png" width="180" /> | <img src="docs/readme/screens/video-places.png" width="180" /> | <img src="docs/readme/screens/map.png" width="180" /> | <img src="docs/readme/screens/itinerary.png" width="180" /> | <img src="docs/readme/screens/place-detail.png" width="180" /> |
|:---:|:---:|:---:|:---:|:---:|
| **내 여행과 일정 초안** | **영상 속 장소** | **여행 지도** | **여행 일정** | **장소 상세와 리뷰 요약** |

## 🏗️ 인프라 아키텍처

<img src="docs/readme/architecture.png" alt="Trova 인프라 구성" width="100%" />

1GB 메모리 무료 서버 한 대에 Caddy, API, Python 분석만 올리고, DB와 대기열과 관측은 바깥 무료 서비스에 맡겼다. 브로커를 같은 서버에 띄울 메모리가 없어서다([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md), [0021](docs/adr/0021-share-job-queue-kafka-optional.md)). 그림에 없는 연동으로 날씨(OpenWeather), 서울 혼잡도, Expo 푸시가 있다.

## 🔧 백엔드에서 신경 쓴 것

- **비동기 분석 대기열**: 영상 분석 요청은 작업을 저장하고 대기열에 넣은 뒤 바로 202로 응답한다. 운영은 무료 Kafka, 브로커가 실패하면 서버 안 대기열로 넘긴다. 저장됐지만 대기열에 없는 작업은 다시 보내고, 같은 작업을 두 번 받아도 한 번만 처리한다([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md), [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md)).
- **무료 한도 안에서 운영**: API 비용 0원이 원칙이다([ADR 0002](docs/adr/0002-cost-zero-free-tiers.md)). Gemini 무료 한도를 지키려고 사용자별 하루 한도를 두고, Java 쪽 Gemini 재시도는 우리 코드 한 곳에서만 한다([ADR 0020](docs/adr/0020-spring-ai-for-gemini-calls.md)).
- **측정으로 결정**: 성능에 관한 결정은 운영이나 격리 환경에서 잰 기록과 원본을 레포에 남기고 링크했다. 결정은 ADR 65건으로 남겼다([목록](docs/adr/README.md)). 운영 측정 예(조건은 아래 접힌 "측정 조건"):
  - 유튜브 영상 분석 성공: 기존 3개 시도, 모두 실패(봇 차단 등) → 새 방식 25개 중 22개 성공(운영 서버, 같은 쇼츠 샘플, [2026-09-30 측정](docs/benchmarks/2026-09-30-youtube-direct-gemini.md))
  - 여행 상세 API 평균 응답: 267 → 105ms(운영 서버, 배포 전후 각 약 20분 QA 계정 2개 수동 조회, 35 → 42건(추정치), 부하 시험 아님, [P4 운영 전후](docs/monitoring/2026-11-19-p4-metrics/README.md))

## 🤖 AI 활용 개발 방식

- 구현은 AI 코딩 에이전트(Claude Code, Codex)가 하고, 매니저 에이전트가 작업을 이슈와 워크트리 단위로 나눠 지시한다.
- 결과는 구현과 다른 세션이나 모델이 정확성, 테스트, 보안, 규칙 네 관점으로 리뷰하고, 측정 숫자는 원본과 대조한다([Codex 작업 목록](docs/codex-tasks/README.md)).
- 배포, 성능 비교, 격리 부하 측정 같은 반복 작업은 스크립트로 자동화했다. **운영 배포는 사람이 승인한다.**

<details>
<summary>서버 내부 구조</summary>

```mermaid
flowchart TB
    Req["앱 요청"] --> Filters

    subgraph Common["공통 관심사"]
        direction LR
        Filters["IpRateLimitFilter<br/>JwtAuthenticationFilter<br/>ShareKeyAuthenticationFilter"]
        Quota["DailyQuotaService<br/>사용자별 무료 한도"]
        Cache["KnownUsers, UserListReads<br/>단일 JVM 캐시"]
        Metrics["RequestDbQueryMetrics<br/>OtlpMetricsConfig"]
    end

    subgraph Web["요청 계층 (controller)"]
        direction LR
        C1["SharesController<br/>PlacesController"]
        C2["TripController<br/>TripDraftController<br/>TripReplanController"]
        C3["RecommendationController<br/>ConversationController<br/>PlacePhotoController"]
        C4["TripEventsController (SSE)<br/>AuthController<br/>Admin*Controller"]
    end

    subgraph Svc["서비스 계층 (기능 패키지)"]
        direction LR
        S1["영상 분석<br/>service, queue, pipeline"]
        S2["일정<br/>planner, replan, recommendation, conversation"]
        S3["함께 편집과 알림<br/>events (SSE), push"]
        S4["관리자<br/>admin, 감사 기록"]
    end

    subgraph Clients["외부 API 연동 (별도 클래스)"]
        direction LR
        E1["geocoding<br/>KakaoLocalApiClient"]
        E2["embedding<br/>GeminiEmbeddingClient"]
        E3["photo<br/>GooglePlacePhotoClient<br/>국내는 KakaoImageSearchClient, GeminiPhotoPicker"]
        E4["weather, congestion, push<br/>날씨, 혼잡도, Expo 푸시"]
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

</details>

<details>
<summary>영상 분석 요청 흐름</summary>

```mermaid
sequenceDiagram
    autonumber
    participant App as 앱
    participant API as API (컨트롤러)
    participant Q as 대기열 (async 또는 Kafka)
    participant S as 분석 서비스
    participant Py as Python 스크립트
    participant G as Gemini
    participant K as 카카오 로컬

    App->>API: 영상 링크 공유
    API->>API: 하루 한도 확인, 작업 저장
    API->>Q: 작업 넣기
    API-->>App: 202 Accepted (작업 번호)
    par 분석
        Q->>S: async는 바로 처리, Kafka는 브로커를 거쳐 리스너가 처리
        S->>Py: 영상 분석 실행
        Py->>G: 자막, 오디오, 프레임 (유튜브는 링크 그대로)
        G-->>Py: 장소 후보
        Py-->>S: 진행 상황, 결과
        S->>K: 장소마다 후보 검색 (병렬)
        K-->>S: 검색 결과
        S->>Py: 후보 고르기, 불확실한 장소 검증
        Py->>G: 고르기, 검증
        G-->>Py: 고른 장소
        Py-->>S: 확정된 장소
        S->>S: 장소 저장, 작업 완료, 일정 초안 대기열에 넣기
    and 폴링
        loop 분석이 끝날 때까지
            App->>API: 진행 상황 조회
            API-->>App: 단계, 찾은 장소 이름
        end
    end
    Note over App,S: 초안이 끝나면 앱에 푸시
```

요청은 `SharesController`에서 `DailyQuotaService`로 한도를 확인하고 `ProcessingJob`을 저장한 뒤 `ShareJobQueue`에 넣는다. 분석은 `PlaceExtractionService`가 맡는다. 카카오 검색 뒤에는 `PlaceSelectionRunner`와 `PlaceVerificationRunner`가 각각 별도 Python 스크립트(`select_place_match.py`, `verify_places.py`)로 Gemini를 불러 후보를 고르고 불확실한 장소를 검증한다. 진행 중에는 찾은 장소 이름을 `FoundPlaceNameStore`에 올려 `GET /api/places/pending` 응답에 보여 준다. 저장됐지만 대기열에 없는 작업은 `StuckJobRequeueService`가 다시 보내고, 같은 작업을 두 번 받아도 한 번만 처리한다([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md), [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md)). Python 쪽 Gemini 호출은 429와 일시 오류에서 지수 백오프로 다시 시도한다(`pipeline-test/extract_places.py`).

</details>

<details>
<summary>기술 스택</summary>

무료 티어가 있는 것만 골랐다.

| 영역 | 사용 |
|---|---|
| 언어, 프레임워크 | Java 21, Spring Boot 4.1, Spring Security(OAuth2 Google, 카카오 + JWT), JPA/Hibernate, Python(분석 파이프라인) |
| DB | Supabase PostgreSQL + pgvector, Caffeine(단일 JVM 캐시) |
| 메시징 | Kafka(Aiven 무료, 브로커 실패 시 서버 안 대기열로 넘김, [ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md)), SSE |
| AI | Gemini API 무료 티어(Spring AI 2 `google-genai`), LangGraph4j, yt-dlp, ffmpeg |
| 외부 API | 카카오 로컬(지오코딩), Google Places(장소 추천, 사진), OpenWeather, 서울 혼잡도, Expo 푸시 |
| 인프라, 관측 | Oracle Cloud E2.1.Micro(1GB, Always Free) + systemd, Caddy([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md)), Micrometer → OTLP → Grafana Cloud([ADR 0039](docs/adr/0039-direct-otlp-metrics-and-external-health-check.md)), k6 |
| 테스트 | JUnit 5, H2, Testcontainers(PostgreSQL 17 + pgvector) |

</details>

<details>
<summary>대표 ADR 6건</summary>

전체 목록은 [docs/adr/README.md](docs/adr/README.md)(65건)에 있다.

| ADR | 결정 | 한 줄 이유 |
|---|---|---|
| [0004](docs/adr/0004-stt-gemini-audio.md) | STT는 Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력 | 작은 서버 자원을 API와 다투지 않고, 호출 한 번으로 STT와 장소 추출 |
| [0005](docs/adr/0005-deploy-e2-micro-systemd.md) | Oracle E2.1.Micro + systemd, k3s 보류 | 무료 A1 용량을 두 달 가까이 못 얻음. 1GB에선 단일 JAR + systemd로 충분 |
| [0020](docs/adr/0020-spring-ai-for-gemini-calls.md) | Java 쪽 Gemini 재시도는 우리 코드 한 곳에서만 | 라이브러리 재시도가 겹쳐 한 요청이 최대 15번 호출될 수 있었음. 무료 하루 한도 보호 |
| [0021](docs/adr/0021-share-job-queue-kafka-optional.md) | 교체 가능한 대기열, 운영은 무료 Kafka | 브로커를 1GB 서버에 띄우지 않음 |
| [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md) | 저장됐지만 대기열에 없는 작업을 다시 보내기 | 저장과 전달 사이 유실 방지, 두 번 받아도 한 번만 실행 |
| [0040](docs/adr/0040-prod-heap-cap-144m.md) | 운영 java 힙 상한을 낮춤 | 영상 분석과 조회가 겹칠 때 힙이 커지며 서버 전체 메모리 부족으로 번지는 것으로 보여(추정) 힙 확장 폭을 막음 |

</details>

<details>
<summary>테스트</summary>

- 테스트: JUnit 1,680개 중 1,667개 통과, 조건부 13개 건너뜀, **실패 0**(2026-11-28, WSL Ubuntu, JDK 21 전체 빌드 기록). 요청당 SQL 수(Hibernate Statistics), 바꾸기 전후 JSON 동일성, pgvector SQL(Testcontainers 실제 PostgreSQL)을 테스트로 고정했다.
- 교차 리뷰 예: H2에서는 pgvector 점수가 0으로 떨어져 틀린 SQL도 테스트를 통과한다는 지적을 다른 모델에게서 받고 Testcontainers 비교를 추가했다([면접 노트](docs/interview/capacity-qa.md)).
- 파이프라인 정확도: [eval/](eval/README.md)의 정답 세트로 장소 추출과 일정 품질을 잰다([ADR 0022](docs/adr/0022-pipeline-regression-eval-evalflow.md)). 정답 세트는 Gemini와 GPT가 같이 낸 장소만 후보로 두고 사람이 판정한다([ADR 0045](docs/adr/0045-answers-from-cross-check.md)).
- 운영 측정 규칙: 2026-11-04부터 운영의 약한 고정 부하 측정은 자동 중단 기준(응답 2초, 오류 1%, 메모리)으로만 하고, 극한은 격리 복제에서 잰다([면접 노트](docs/interview/capacity-qa.md)).
- CI: GitHub Actions는 아직 없다. 커밋 전에 `./gradlew build`를 로컬에서 돌린다.

</details>

<details>
<summary>로컬 실행</summary>

JDK 21, Python 3, yt-dlp와 ffmpeg, pgvector 확장을 켠 PostgreSQL이 있으면 돌릴 수 있다. 비밀값은 환경 변수로만 넣는다.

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

<details>
<summary>측정 조건과 그 밖의 측정</summary>

- 유튜브: 기존 방식은 yt-dlp 다운로드, 새 방식은 Gemini에 유튜브 링크를 직접 넣는 방식이다. 원문 표기는 "3/3 봇 차단, 1개는 삭제된 영상"이다. 새 방식의 실패 3개(삭제 2, 비공개 1)는 두 방식 모두, 로컬과 운영 모두에서 실패했다.
- 여행 상세: 부하 시험이 아니고, 같은 여행과 장소 수를 통제한 실험도 아니다. 건수는 Grafana `increase` 집계를 반올림한 추정치다. 같은 배포에서 요청당 SQL은 운영 지표로 2개다(바꾸기 전 5개는 로컬 테스트 값).
- 인덱스: 장소 목록 인덱스는 격리 실험(앱과 DB 각 1 CPU, 합성 16만 행, 인덱스 없음, 있음, 있음, 없음 순서로 번갈아 잰 ABBA 방식)에서 p95(느린 쪽 5% 경계 응답 시간) 2,793 → 56.8ms였지만, 운영(277행)에서는 차이가 없었다([격리 실험](docs/monitoring/2026-11-02-index-abba.md), [운영 전후](docs/monitoring/2026-11-04-prod-index.md)).
- 표본 수: 운영 표본 약 7.7건으로 "여행 상세는 변화 없음"이라 판단했다가, 30건으로 다시 재서 352 → 259ms 개선을 확인했다([1단계](docs/monitoring/2026-11-18-perf-phase1/README.md)).
- 실패와 정정도 남긴다. "예열이 원인"이라던 틀린 판단([ADR 0040](docs/adr/0040-prod-heap-cap-144m.md))과 실패한 측정 회차도 기록에 둔다.
- 서버 메모리 아끼기(진행 중, [시리즈 목차](docs/memory-diet/README.md)): 0단계 격리 복제(앱 0.125 CPU, 가짜 외부 API)에서 `MALLOC_ARENA_MAX=2`로 java RSS(프로세스가 실제 차지한 메모리) 631 → 491MiB, 사진과 영상 분석이 섞인 부하는 가상 사용자(VU) 3~10명에서 8회 중 7회 java 종료. 운영 효과는 아직 확인하지 않았다([0단계](docs/memory-diet/00-baseline/README.md)).
- 그 밖의 측정(빈 시간 추천, 운영 한계, GC)과 경로별 개선안: [docs/monitoring/](docs/monitoring/), [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md), [개선안](docs/monitoring/2026-11-25-load-test/improvements.md)

</details>

## 📚 문서

- [docs/adr](docs/adr/README.md): 결정 기록
- [docs/memory-diet](docs/memory-diet/README.md): 서버 메모리 아끼기 시리즈
- [docs/monitoring](docs/monitoring/): 운영과 격리 환경 측정 기록

<sub>그림의 아이콘: [Simple Icons](https://simpleicons.org) 13.21.0 (CC0 1.0). 로고는 각 상표권자 소유다. 그림 원본은 [docs/readme/](docs/readme/)에 있다.</sub>

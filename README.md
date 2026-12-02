# Trova Backend

> 인스타그램·유튜브 여행 영상 링크를 공유하면, AI가 영상에 나온 장소를 뽑아 지도와 여행 일정으로 정리해 주는 서비스의 백엔드입니다.

**1GB 메모리 무료 서버 한 대**에서 **API 비용 0원**([ADR 0002](docs/adr/0002-cost-zero-free-tiers.md))으로 운영합니다. 모든 성능 결정은 측정 기록과 원본을 레포에 커밋하고 링크합니다.

## 핵심 기능

| 기능 | 설명 |
|---|---|
| 영상 → 장소 자동 추출 | 링크 하나로 자막·오디오·화면(프레임)을 Gemini에 넣어 장소를 찾고, 카카오·Google로 좌표를 붙입니다(비동기 대기열) |
| 자동 일정 초안 | 저장한 장소로 동선을 고려한 일정 초안을 만들고, 사용자가 승인해야 반영합니다([ADR 0008](docs/adr/0008-auto-draft-needs-approval.md)) |
| 일정 재구성·대안 찾기 | 빈 시간 장소 추천, 비슷한 장소 대안(pgvector 임베딩 + 개인화 점수), 말로 일정 바꾸기 |
| 함께 편집 | 공유 링크로 여행 복사·멤버 편집, SSE로 변경 사항을 실시간 전달([ADR 0046](docs/adr/0046-trip-share-link.md), [0054](docs/adr/0054-trip-change-stream.md)) |
| 운영 도구 | 관리자 조치 + 감사 기록을 한 트랜잭션으로([ADR 0026](docs/adr/0026-admin-action-atomic-audit.md)), 사용자별 무료 한도 |

<!-- 화면 이미지 자리: docs/readme/ 에 앱 화면 3~4장(공유 → 장소 목록 → 지도 → 일정)을 넣는다 -->
- 앱(Android·PWA): _스토어 링크 자리_ — 프론트엔드·앱은 별도 레포입니다.
- 화면 이미지: _자리 표시_ (`docs/readme/`)

## 핵심 숫자

모든 숫자는 레포 안 기록에서 가져왔습니다. **운영**은 실제 운영 서버, **복제**는 운영 사양을 흉내 낸 로컬 Docker, **로컬**은 개발용 Mac입니다.

| 무엇을 | 기존 → 개선 | 측정 조건 | 근거 |
|---|---|---|---|
| 유튜브 영상 분석 시간(중앙값) | 38.8초 → **6.3초** | 로컬, 유튜브 쇼츠 25개 중 둘 다 성공한 22개. 다운로드 방식 → Gemini에 유튜브 링크 직접 입력. 운영에서는 기존 방식이 봇 차단으로 **전부 실패** → 22/25 성공(중앙 4.7초) | [2026-09-30 측정](docs/benchmarks/2026-09-30-youtube-direct-gemini.md) |
| 운영 JVM GC 멈춤 | Full GC **5~9.8초** → 1초 넘는 멈춤 **0회**(최대 0.21초) | 운영, Serial GC → G1 + java 스왑 금지(`MemorySwapMax=0`) 적용 뒤 관찰 | [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md) |
| 장소 목록 API p95(40 VU) | 2,793ms → **56.8ms** | 복제, 사용자 160명 × 장소 1,000개, `(user_id, created_at, id)` 인덱스만 넣고 빼며 ABBA 순서로 반복. DB CPU 97% → 16% | [인덱스 ABBA](docs/monitoring/2026-11-02-index-abba.md) |
| 여행 상세 API | 요청당 SQL 5 → **2**, 평균 267 → **105ms** | 운영, 배포 전후 에뮬레이터·시뮬레이터로 사람 속도 조회(후 표본 42건) | [여행 상세 분석](docs/monitoring/2026-11-18-perf-phase1/trip-detail-analysis.md) |
| 빈 시간 장소 추천 API | 요청당 SQL 20.15 → **3.48**, p95 2,104 → **873ms** | 운영, 같은 방식 약 20분 표본(전 35건·후 25건). p50은 342 → 492ms로 늘었음(응답 종류 구성 차이로 추정) | [빈 시간 추천 분석](docs/monitoring/2026-11-19-p4-metrics/gap-recommendations-analysis.md) |

> 인덱스 개선은 **운영에서는 차이가 없었습니다**(운영 테이블 277행, 쿼리 0.26ms). 데이터가 늘었을 때를 위한 선제 조치로 정리했습니다([운영 전후](docs/monitoring/2026-11-04-prod-index.md)).

## 기술 스택

| 영역 | 사용 |
|---|---|
| 언어 | Java 21, Python(영상 분석 파이프라인) |
| 프레임워크 | Spring Boot 4.1, Spring Security(OAuth2 Google·카카오 + JWT), Spring Data JPA/Hibernate, springdoc(로컬에서만, [ADR 0010](docs/adr/0010-api-docs-springdoc-local-only.md)) |
| DB | Supabase PostgreSQL + pgvector, Caffeine(단일 JVM 캐시) |
| 메시징 | Apache Kafka(Aiven 무료) — 브로커 실패 시 서버 안 대기열로 전환([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md)), SSE(실시간 편집) |
| AI | Gemini API 무료 티어(Spring AI 2 `google-genai`), LangGraph4j(일정 초안·재구성 그래프), yt-dlp·ffmpeg |
| 외부 API | 카카오 로컬(지오코딩), Google Places |
| 인프라 | Oracle Cloud E2.1.Micro(1GB, Always Free) + systemd, Caddy([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md)) |
| 관측 | Micrometer → OTLP → Grafana Cloud(지표·경보), 외부 헬스 체크([ADR 0039](docs/adr/0039-direct-otlp-metrics-and-external-health-check.md), [0041](docs/adr/0041-grafana-cloud-alert-rules-and-routing.md)), k6·Prometheus(측정) |
| 테스트 | JUnit 5, H2, Testcontainers(PostgreSQL 17 + pgvector) |

## 아키텍처

```mermaid
flowchart LR
    App["앱 (Android · PWA)"] -->|HTTPS| Caddy["Caddy"]
    Caddy --> API["Spring Boot API<br/>(java -Xmx144m, systemd)"]

    subgraph Server["Oracle E2.1.Micro · RAM 1GB · 무료"]
        Caddy
        API
        Py["Python 분석 파이프라인<br/>(yt-dlp · ffmpeg)"]
    end

    API -->|JPA| DB[("Supabase Postgres<br/>+ pgvector")]
    API <-->|작업 대기열| Kafka[["Kafka (Aiven 무료)<br/>실패 시 서버 안 대기열"]]
    API -->|작업 실행| Py
    Py --> Gemini["Gemini API<br/>(장소 추출 · STT)"]
    API --> Gemini
    API --> Ext["카카오 로컬 · Google Places"]
    API -->|SSE| App
    API -->|OTLP 지표| Grafana["Grafana Cloud<br/>(대시보드 · 경보)"]
    Probe["외부 헬스 체크"] -.-> Caddy
```

영상 분석 흐름: `POST /api/shares`(링크 제출, 바로 응답) → 대기열 → Python 파이프라인(다운로드·자막·오디오·프레임 → Gemini 2단계 추출) → 지오코딩 → `GET /api/places/pending`(폴링) → `GET /api/places`.

## 문제 해결 사례

### 1. 1GB 무료 서버에서 JVM이 멈추고 무너지던 문제

| 단계 | 내용 |
|---|---|
| 문제 | 평소 p95 400ms 정도인 API에서 요청이 3초 시간 초과. 영상 분석과 조회가 겹치면 조회 오류가 38~55%까지 올라감 |
| 원인 | ① GC를 지정하지 않아 작은 서버에서 Serial GC가 자동 선택 → Full GC 5~9.8초 멈춤. ② G1으로 바꾼 뒤에도 커널이 java 메모리를 스왑으로 밀어내 GC가 느려짐. ③ 힙 상한 384MiB에서 G1이 부하 중 힙을 180~244MiB로 키워 서버 전체 메모리 부족 |
| 측정 | Prometheus `jvm_gc_pause_seconds_max`, GC 로그, NMT. 복제(CPU 0.125코어 고정)에서 설정 비교 → 운영에서 테스트 계정으로 직접 부하(끝나고 삭제) |
| 해결 | G1 전환 → java 서비스 스왑 금지 → 힙 상한 144MiB. 모두 systemd drop-in 한 줄이라 되돌리기 쉬움 |
| 결과 | 1초 넘는 GC 멈춤 0회(최대 0.21초). 같은 섞인 부하(조회 50 + 릴스 5)에서 조회 오류 38.4~55.3% → 4.6~15.2%, 힙 부족 종료 0회(운영, 회차당 약 20분, 조건당 1~3회). 조회만 100명 p95 1.1초·오류 0%, 300명에서도 프로세스는 죽지 않음(운영, 2026-11-08) |
| 상세 | [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md) · [ADR 0040](docs/adr/0040-prod-heap-cap-144m.md) · [Full GC 분석](docs/monitoring/2026-11-04-full-gc-analysis.md) · [운영 한계 실측](docs/monitoring/2026-11-08-prod-limit.md) · [문제 기록](docs/monitoring/2026-11-04-capacity-issue-log.md) |

배운 점: 복제에서 CPU를 고정 상한으로 두면 버스트형 서버의 한계를 3~4배 비관적으로 봅니다. 복제는 설정 비교에만 쓰고, 절대 숫자는 운영에서 확인합니다.

### 2. 응답 시간의 대부분이 "SQL 시간"이 아니라 "DB 왕복 횟수"였던 문제

| 단계 | 내용 |
|---|---|
| 문제 | 여행 상세가 주요 화면 API 중 가장 느림(운영 p95 353ms). 빈 시간 추천은 왜 느린지(외부 검색 vs DB) 구분이 안 됨 |
| 원인 | 응답 분해: 쿼리 실행 0.26ms, 서버 → DB 왕복 약 31ms. 일차마다 장소를 따로 읽는 N+1, EAGER 연관으로 같은 여행을 두 번 읽음, 추천 후보마다 개인화 점수용 DB 왕복 2회 |
| 측정 | 요청당 SQL 수 지표(`trova.db.queries.per.request`, Hibernate `StatementInspector`)를 먼저 운영에 배포. 전후 같은 방식(에뮬레이터·시뮬레이터, 재시작 31분 뒤 약 20분) |
| 해결 | 엔티티 매핑은 그대로 두고 그 경로만 scalar 조회로(5 → 2회). 추천 후보 점수는 묶음 SQL 한 번으로. 바꾸기 전에 기존 응답 JSON과 바이트 단위로 같은지 비교하는 테스트를 먼저 만듦 |
| 결과 | 여행 상세 평균 267 → 105ms, 초안 상세 438 → 199ms, 빈 시간 추천 SQL 20.15 → 3.48회·p95 2,104 → 873ms(모두 운영). 로컬 H2에서는 차이가 거의 없음 → "병목은 CPU가 아니라 왕복 횟수"의 근거 |
| 상세 | [1단계](docs/monitoring/2026-11-18-perf-phase1/README.md) · [여행 상세 분석](docs/monitoring/2026-11-18-perf-phase1/trip-detail-analysis.md) · [P4 지표](docs/monitoring/2026-11-19-p4-metrics/README.md) · [빈 시간 추천](docs/monitoring/2026-11-19-p4-metrics/gap-recommendations-analysis.md) · [ADR 0034](docs/adr/0034-place-list-scalar-read.md) |

H2만으로는 pgvector SQL 오류를 못 잡는다는 교차 리뷰 지적을 받아, Testcontainers(PostgreSQL 17 + pgvector)로 사용자 5명 × 후보 14개의 점수·순서가 이전 경로와 같은지 비교했습니다. 같은 계열의 첫 사례는 장소 목록 N+1(요청당 SQL 22 → 2, 로컬 중앙값 362 → 106ms, [기록](docs/benchmarks/2026-09-27-places-list-n-plus-one.md))입니다.

### 3. 데이터센터 IP에서 유튜브 분석이 전부 실패하던 문제

| 단계 | 내용 |
|---|---|
| 문제 | 운영 서버에서 유튜브 분석이 모두 실패. 로컬(가정용 IP)에서는 성공 |
| 원인 | yt-dlp 다운로드를 유튜브가 봇으로 차단(`Sign in to confirm you're not a bot`) |
| 측정 | 같은 쇼츠 25개(5개 도시 × 5개)로 기존 방식(다운로드 → 자막·오디오·프레임)과 Gemini 유튜브 링크 직접 입력을 로컬·운영에서 비교 |
| 해결 | 서버가 영상을 내려받지 않고 Gemini에 링크를 넘김. Gemini가 접근하지 못하면(403/400) 다운로드 방식으로 한 번 더 시도 |
| 결과 | 운영 성공 0 → 22/25(실패 3개는 삭제·비공개 영상). 로컬 중앙값 38.8 → 6.3초. 찾은 장소 86 → 112곳(정답 목록이 없던 때라 정확도로 단정하지 않음) |
| 상세 | [측정 기록](docs/benchmarks/2026-09-30-youtube-direct-gemini.md) · [ADR 0004](docs/adr/0004-stt-gemini-audio.md) |

인스타 영상은 프레임 뽑기를 지점별 seek로 바꿨더니 빨라졌지만 메모리가 218MiB로 늘었습니다. 디코더를 `-threads 1`, 2개씩으로 묶어 9.46초·80.4MiB로 맞췄습니다(운영 서버 임시 폴더, 같은 영상 3회 중앙값. 예전 전체 디코딩은 20.1초·72.5MiB, [기록](docs/bench/insta-e2e-after-frame-seek-20261104.md)).

### 4. API 요청마다 서버 세션이 쌓이던 문제

| 단계 | 내용 |
|---|---|
| 문제 | JWT로 인증하는 앱 요청에도 `JSESSIONID`가 매번 발급됨 |
| 원인 | Spring Security 기본 동작 두 가지(TRACE 로그로 확인): 401 때 "로그인 후 돌아갈 요청"을 세션에 저장, JWT 인증 결과를 세션 저장소에 기록 |
| 측정 | 로컬, `GET /api/trips` 1,000회(동시 8), `tomcat.sessions.active.current` |
| 해결 | `NullRequestCache`, JWT 인증만 요청 속성에 두는 `SecurityContextRepository`. 웹 세션 로그인은 그대로 |
| 결과 | 활성 세션 1,000 → 0개. 회귀 방지 통합 테스트 추가 |
| 상세 | [측정 기록](docs/benchmarks/2026-09-29-api-session-leak.md) |

## 주요 설계 결정 (ADR)

전체 목록은 [docs/adr/README.md](docs/adr/README.md)에 있습니다(65건).

| ADR | 결정 | 한 줄 이유 |
|---|---|---|
| [0002](docs/adr/0002-cost-zero-free-tiers.md) | API 비용 0원, 무료 티어 + 재시도 | 개인 서비스라 고정비 없이 운영. 무료 한도를 코드(백오프·사용자 한도)에 반영 |
| [0004](docs/adr/0004-stt-gemini-audio.md) | STT는 Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력 | 셀프호스팅은 작은 서버 자원을 API와 다툼. 무료 티어로 0원, 호출 한 번으로 STT와 장소 추출 |
| [0005](docs/adr/0005-deploy-e2-micro-systemd.md) | Oracle E2.1.Micro + systemd, k3s 보류 | 무료 A1 용량을 두 달 가까이 못 얻음. 1GB에서 k3s는 자원이 모자라고 단일 JAR + systemd로 충분 |
| [0020](docs/adr/0020-spring-ai-for-gemini-calls.md) | Gemini 호출은 Spring AI, 재시도는 우리 코드 한 곳에서만 | 라이브러리 기본 재시도가 겹쳐 한 요청이 최대 15번 호출될 수 있었음 → 무료 하루 한도 보호 |
| [0021](docs/adr/0021-share-job-queue-kafka-optional.md) | 영상 분석 시작은 교체 가능한 대기열, 운영은 무료 Kafka | 브로커를 1GB 서버에 띄우지 않음. 브로커 실패 시 서버 안 대기열로 |
| [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md) | 아웃박스 대신, 저장됐지만 대기열에 없는 작업을 다시 보내기 | 저장과 전달 사이 유실을 막고, 처리는 상태 확인·id 잠금으로 두 번 받아도 한 번만 실행 |
| [0040](docs/adr/0040-prod-heap-cap-144m.md) | 운영 힙 상한 384 → 144MiB | 힙 확장이 서버 전체 메모리 부족으로 번지던 것을 막음(사례 1) |
| [0022](docs/adr/0022-pipeline-regression-eval-evalflow.md) | 장소 추출 회귀는 정답 세트 한 곳(`eval/extraction/answers.csv`)으로 측정 | 프롬프트·모델 변경 전후를 같은 기준으로 비교 |

## 테스트와 품질

- **테스트**: JUnit 테스트 1,680개 중 1,667개 통과, 조건부 13개 건너뜀, 실패 0(2026-11-28 전체 빌드 기록, [experience-notes](docs/experience-notes.md)). 테스트 이름은 한글 문장.
  - 성능 회귀는 테스트로 고정: Hibernate Statistics로 요청당 SQL 수 검증, 바꾸기 전 응답과 JSON 동일성 비교, 구현을 일부러 틀리게 바꿔 테스트가 실패하는지 확인(변형 검사).
  - pgvector SQL은 Testcontainers의 실제 PostgreSQL + pgvector에서 검증(Docker 없으면 그 테스트만 건너뜀).
- **파이프라인 정확도**: [eval/](eval/README.md)에서 정답 세트로 장소 추출·일정 품질을 측정([ADR 0022](docs/adr/0022-pipeline-regression-eval-evalflow.md), [0045](docs/adr/0045-answers-from-cross-check.md)).
- **검수 방식**: PR 리뷰는 정확성·테스트·보안·규칙(ADR·CLAUDE.md) 네 관점으로 보고, 구현한 것과 다른 AI 모델로 교차 리뷰합니다. 결정은 [ADR](docs/adr/), 작업 기록은 [experience-notes](docs/experience-notes.md).
- **CI**: GitHub Actions 워크플로는 아직 없습니다. 커밋 전 `./gradlew build`를 로컬에서 실행하고, 의존성은 Dependabot으로 확인합니다.
- **운영 측정 규칙**: 운영 부하는 약한 고정 부하 + 자동 중단 기준(응답 2초·오류 1%·메모리)으로만, 극한은 복제에서([면접 노트](docs/interview/capacity-qa.md), [부하 측정 매뉴얼](docs/monitoring/load-testing-manual.md)).

## 로컬 실행

필요한 것: JDK 21, Python 3(영상 분석), yt-dlp·ffmpeg, PostgreSQL(개발 DB). 비밀값은 커밋하지 않고 환경 변수로만 넣습니다.

```bash
# 환경 변수 이름 예시 (값은 각자 준비)
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/trova
export SPRING_DATASOURCE_USERNAME=...
export SPRING_DATASOURCE_PASSWORD=...
export JWT_SECRET=...
export GEMINI_API_KEY=...
export KAKAO_REST_API_KEY=...
export GOOGLE_PLACES_API_KEY=...
export GOOGLE_CLIENT_ID=...  GOOGLE_CLIENT_SECRET=...   # 로그인용
export KAKAO_CLIENT_ID=...   KAKAO_CLIENT_SECRET=...
export API_DOCS_ENABLED=true   # /swagger-ui.html

./gradlew build
./gradlew bootRun
```

- 대기열 기본값은 서버 안 대기열(`APP_QUEUE_TYPE` 미설정)이라 Kafka 없이 실행됩니다.
- 분석 파이프라인만 따로 돌려 보려면 [pipeline-test/](pipeline-test/)를 봅니다.

## 배운 점

- **숫자에는 조건을 붙인다.** 같은 인덱스가 복제에서는 p95 98% 감소, 운영에서는 효과 없음이었습니다. 어디서, 몇 건으로, 무엇과 비교했는지가 숫자만큼 중요했습니다.
- **표본 수를 같이 적는다.** 첫 운영 표본 약 7.7건으로 "여행 상세는 변화 없음"이라 판단했다가, 30건으로 다시 재서 352 → 259ms 개선을 확인했습니다([1단계](docs/monitoring/2026-11-18-perf-phase1/README.md)).
- **비싼 해결 전에 설정과 횟수를 본다.** GC 종류, 스왑, 힙 상한, DB 왕복 횟수처럼 되돌리기 쉬운 것부터 바꿨고, 서버 증설·언어 교체는 측정으로 필요성이 확인될 때까지 미뤘습니다.
- **실패와 정정도 남긴다.** "예열이 원인"이라던 판단이 틀렸던 것([ADR 0040](docs/adr/0040-prod-heap-cap-144m.md))처럼, 틀린 결론과 실패한 측정 회차도 지우지 않고 기록에 둡니다.

## 다음 개선

- **서버 메모리 아끼기 시리즈 — 진행 중** ([PR #588](https://github.com/Trovapp/trova-backend/pull/588), 머지 전 · 문서 위치 `docs/memory-diet/`)
  - 0단계 기준 측정에서, **복제 조건**(앱 CPU 0.125, 외부 API는 가짜 서버, Mac arm64)에서는 사진·영상 분석이 섞인 부하가 3~10 VU에서 끝났습니다(8회 중 7회 java 종료, 1회 멈춤). 조회만이면 50 VU까지 5xx 0이었습니다.
  - 복제에서 `MALLOC_ARENA_MAX=2` 하나로 java RSS 631 → 491MiB. 운영 기대치는 약 25~50MiB로 **추정**이며 아직 운영에서 확인하지 않았습니다.
  - 운영에 같은 일이 난다는 근거는 아직 없습니다. 다음 단계는 JVM 옵션 → 풀 크기 → 무거운 작업 동시 실행 제한과 429/503 정상 거절 순서입니다.
- 격리 부하 테스트에서 나온 경로별 개선안(상세 조회 할당 줄이기, SSE 슬롯 해제, 빈 시간 추천 캐시 등): [개선안](docs/monitoring/2026-11-25-load-test/improvements.md) · [부하 테스트 보고서](docs/monitoring/2026-11-25-load-test/README.md)
- GitHub Actions로 `./gradlew build` 자동 실행

# Trova Backend

> 인스타그램·유튜브 여행 영상 링크를 공유하면, AI가 영상에 나온 장소를 뽑아 지도와 여행 일정으로 정리해 주는 서비스의 백엔드입니다.

**1GB 메모리 무료 서버 한 대**에서 **API 비용 0원**([ADR 0002](docs/adr/0002-cost-zero-free-tiers.md))으로 운영합니다. 모든 성능 결정은 측정 기록과 원본을 레포에 커밋하고 링크합니다.

**3줄 요약**
1. 영상 링크 → Gemini 장소 추출 → 카카오 지오코딩 → 지도·일정까지 비동기로 처리하는 Spring Boot 백엔드를, 무료 서버(RAM 1GB)와 무료 API 한도 안에서 운영합니다.
2. GC·스왑·힙 상한·DB 왕복 횟수처럼 되돌리기 쉬운 설정과 횟수부터 측정해 고쳤습니다(아래 숫자는 모두 조건·표본 수와 함께 적고, 추정은 추정이라고 표시).
3. 결정은 ADR 65건, 측정은 원본 파일까지 레포에 남겨 숫자마다 근거 문서로 바로 갈 수 있습니다.

## 핵심 기능

| 기능 | 설명 |
|---|---|
| 영상 → 장소 자동 추출 | 링크 하나로 자막·오디오·화면(프레임)을 Gemini에 넣어 장소를 찾고, 카카오 로컬 API로 좌표를 붙입니다(비동기 대기열). Google Places는 장소 추천·사진에만 씁니다 |
| 자동 일정 초안 | 저장한 장소로 동선을 고려한 일정 초안을 만들고, 사용자가 승인해야 반영합니다([ADR 0008](docs/adr/0008-auto-draft-needs-approval.md)) |
| 일정 재구성·대안 찾기 | 빈 시간 장소 추천, 비슷한 장소 대안(pgvector 임베딩 + 개인화 점수), 말로 일정 바꾸기 |
| 함께 편집 | 공유 링크로 여행 복사·멤버 편집, SSE로 변경 사항을 실시간 전달([ADR 0046](docs/adr/0046-trip-share-link.md), [0054](docs/adr/0054-trip-change-stream.md)) |
| 운영 도구 | 관리자 조치 + 감사 기록을 한 트랜잭션으로([ADR 0026](docs/adr/0026-admin-action-atomic-audit.md)), 사용자별 무료 한도 |

<!-- 화면 이미지 자리: docs/readme/ 에 앱 화면 3~4장(공유 → 장소 목록 → 지도 → 일정)을 넣는다 -->
- 앱(Android·PWA): _스토어 링크 자리_ — 프론트엔드·앱은 별도 레포입니다.
- 화면 이미지: _자리 표시_ (`docs/readme/`)

## 핵심 숫자

모든 숫자는 레포 안 기록에서 가져왔습니다. **운영**은 실제 운영 서버, **복제**는 운영 사양을 흉내 낸 로컬 Docker, **로컬**은 개발용 Mac입니다.

| 무엇을 | 기존 → 개선 | 조건(요약) | 근거 |
|---|---|---|---|
| 유튜브 영상 분석 성공 | 운영 기존 방식 **3개 중 3개 봇 차단** → 새 방식 **22/25** | 운영, 쇼츠 25개[^yt] | [2026-09-30 측정](docs/benchmarks/2026-09-30-youtube-direct-gemini.md) |
| 유튜브 영상 분석 시간(중앙값) | 38.8초 → **6.3초** | 로컬, 둘 다 성공한 22개, 스크립트 기준[^yt] | 같은 기록 |
| 운영 JVM GC 멈춤 | Full GC **5~9.8초** → 1초 넘는 멈춤 **0회**(최대 0.21초) | 운영, 스왑 금지 뒤 저부하 관찰[^gc] | [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md) |
| 섞인 부하의 GC 멈춤 | 0.5초 넘는 멈춤 **회차당 3~11번, 최대 1.1초** | 운영, 조회 50 + 릴스 5, 힙 144MiB[^gc] | [ADR 0040](docs/adr/0040-prod-heap-cap-144m.md) |
| 섞인 부하의 조회 오류(힙 상한) | 384MiB는 회차에 따라 2~4%(2회)·38~55%(4회)로 갈림 → 144MiB 4회 **15.1·8.3·4.7·0.7%** | 운영, 조회 50 + 릴스 5[^heap] | [ADR 0040](docs/adr/0040-prod-heap-cap-144m.md) |
| 조회만 동시 100명 | p95 **1.1초**, 오류 0% | 운영, 2026-11-08, 힙 384MiB[^limit] | [운영 한계 실측](docs/monitoring/2026-11-08-prod-limit.md) |
| 장소 목록 API p95(40명 동시) | 2,793ms → **56.8ms** | 복제 격리 실험, 인덱스만 넣고 빼기[^abba] | [인덱스 ABBA](docs/monitoring/2026-11-02-index-abba.md) |
| 여행 상세 API | 요청당 SQL 5 → **2**, 평균 267 → **105ms** | 운영, 사람 속도 조회, 표본 35 → 42건[^trip] | [P4 운영 전후](docs/monitoring/2026-11-19-p4-metrics/README.md) |
| 빈 시간 장소 추천 API | 요청당 SQL 20.15 → **3.48**, p95 2,104 → **873ms** | 운영, 표본 35 → 25건, p50은 늘었음[^gap] | [빈 시간 추천 분석](docs/monitoring/2026-11-19-p4-metrics/gap-recommendations-analysis.md) |

> 인덱스 개선은 **운영에서는 차이가 없었습니다**(운영 테이블 277행, 장소 목록 쿼리 실행 0.26ms). 데이터가 늘었을 때를 위한 선제 조치로 정리했습니다([운영 전후](docs/monitoring/2026-11-04-prod-index.md)).

[^yt]: 같은 쇼츠 25개(5개 도시 × 5개). 운영(데이터센터 IP)에서 기존 방식(yt-dlp 다운로드)은 시도한 3개가 모두 봇 차단(1개는 삭제 영상)이었고, 새 방식(Gemini에 유튜브 링크 직접 입력)은 22/25 성공(중앙 4.7초). 실패 3개는 삭제 2·비공개 1로 두 방식·두 환경 모두 실패. 시간은 영상 하나를 처리하는 **스크립트 기준이며 서버 API·지오코딩 시간은 빠져 있습니다**.
[^gc]: 0.21초는 Serial GC → G1 + java 스왑 금지(`MemorySwapMax=0`) 적용 뒤 평소 사용(저부하) 구간 관찰값입니다(11-06 15:37~11-07 12:00, 최대 0.21초는 재시작 직후, 밤사이 최대 99.5ms). 영상 분석과 조회를 섞은 부하(힙 144MiB, 3회)에서는 0.5초 넘는 멈춤이 회차당 3~11번, 최대 1.1초였습니다. 두 숫자는 조건이 달라 서로 대신하지 않습니다.
[^heap]: 매번 새로 켠 서버, 회차당 약 20분, 조건당 1~4회. 384MiB에서 무너진 회차는 G1이 부하 중 힙을 180~244MiB로 키웠고(GC 직후 실제 사용량은 최대 115MiB) 남은 메모리가 43~66MiB까지 내려갔습니다. 늘어난 힙이 스왑·페이지 캐시 부족으로 이어져 GC가 더 느려지는 악순환으로 보지만 **추정**입니다. 144MiB는 4회 모두 384MiB의 나쁜 쪽보다 낮았고, 첫 3회는 힙 부족 종료·재시작 0회였습니다. "항상 좋아진다"가 아니라 "측정한 회차에서 144MiB 쪽이 일관되게 좋았다"까지가 근거입니다.
[^limit]: 조회만 단계별로 올린 측정(운영, 테스트 계정). 1.1초는 2026-11-08 힙 384MiB 설정 값이고, 144MiB로 다시 잰 r25는 100명 p95 1.07초·오류 0%였습니다. 300명(384MiB)에서는 프로세스는 살아 있었지만 p95 10초(시간 초과)·오류 33%였습니다.
[^abba]: ABBA는 "인덱스 없음 → 있음 → 있음 → 없음" 순서로 같은 측정을 반복해 시간에 따른 흔들림을 상쇄하는 방법입니다. 앱·DB 각 1 CPU, 앱 힙 384MiB(`-Xmx384m`), 로컬 Docker DB, 사용자 160명 × 장소 1,000개, 단계마다 45초(첫 15초 제외), 같은 조건 2회. 숫자는 40명 동시(VU, k6 가상 사용자) 실행의 p95 두 개의 평균이며 신뢰구간은 내지 않았습니다. DB CPU 97% → 16%.
[^trip]: 운영, 배포 전후 Android 에뮬레이터·iOS 시뮬레이터로 사람 속도 조회(약 20분, 배포 뒤는 재시작 31분 뒤). 배포 전 35건(평균 267·p95 352ms), 배포 뒤 42건(평균 105·p95 201ms). 부하 시험이 아니고 같은 여행·장소 수를 통제한 실험도 아닙니다.
[^gap]: 운영, 같은 방식 약 20분 표본. p50은 342 → 492ms로 늘었습니다. 개선 뒤 표본에 외부 검색이 들어가는 느린 응답 비율이 높았던 것으로 보지만, 개선 전 응답 종류 비율을 기록하지 않아 **추정**입니다.

## 기술 스택

| 영역 | 사용 |
|---|---|
| 언어 | Java 21, Python(영상 분석 파이프라인) |
| 프레임워크 | Spring Boot 4.1, Spring Security(OAuth2 Google·카카오 + JWT), Spring Data JPA/Hibernate, springdoc(로컬에서만, [ADR 0010](docs/adr/0010-api-docs-springdoc-local-only.md)) |
| DB | Supabase PostgreSQL + pgvector, Caffeine(단일 JVM 캐시) |
| 메시징 | Apache Kafka(Aiven 무료) — 브로커 실패 시 서버 안 대기열로 전환([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md)), SSE(실시간 편집) |
| AI | Gemini API 무료 티어(Spring AI 2 `google-genai`), LangGraph4j(일정 초안·재구성 그래프), yt-dlp·ffmpeg |
| 외부 API | 카카오 로컬(지오코딩은 이것만), Google Places(장소 추천·사진) |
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
| [0040](docs/adr/0040-prod-heap-cap-144m.md) | 운영 힙 상한 384 → 144MiB | 부하 중 힙 확장이 서버 전체 메모리 부족으로 번지던 것을 막음(핵심 숫자 표의 힙 상한 줄) |
| [0022](docs/adr/0022-pipeline-regression-eval-evalflow.md) | 장소 추출 회귀는 정답 세트 한 곳(`eval/extraction/answers.csv`)으로 측정 | 프롬프트·모델 변경 전후를 같은 기준으로 비교 |

## 테스트와 품질

- **테스트**: JUnit 테스트 1,680개 중 1,667개 통과, 조건부 13개 건너뜀, 실패 0(2026-11-28 전체 빌드 기록, [experience-notes](docs/experience-notes.md)). 테스트 이름은 한글 문장.
  - 성능 회귀는 테스트로 고정: Hibernate Statistics로 요청당 SQL 수 검증, 바꾸기 전 응답과 JSON 동일성 비교, 구현을 일부러 틀리게 바꿔 테스트가 실패하는지 확인(변형 검사).
  - pgvector SQL은 Testcontainers의 실제 PostgreSQL + pgvector에서 검증(Docker 없으면 그 테스트만 건너뜀).
- **파이프라인 정확도**: [eval/](eval/README.md)에서 정답 세트로 장소 추출·일정 품질을 측정([ADR 0022](docs/adr/0022-pipeline-regression-eval-evalflow.md), [0045](docs/adr/0045-answers-from-cross-check.md)).
- **검수 방식**: 아래 [AI 활용 개발 방식](#ai-활용-개발-방식) 참고. 결정은 [ADR](docs/adr/), 작업 기록은 [experience-notes](docs/experience-notes.md).
- **CI**: GitHub Actions 워크플로는 아직 없습니다. 커밋 전 `./gradlew build`를 로컬에서 실행하고, 의존성은 Dependabot으로 확인합니다.
- **운영 측정 규칙**: 운영 부하는 약한 고정 부하 + 자동 중단 기준(응답 2초·오류 1%·메모리)으로만, 극한은 복제에서([면접 노트](docs/interview/capacity-qa.md), [부하 측정 매뉴얼](docs/monitoring/load-testing-manual.md)).

## AI 활용 개발 방식

AI 코딩 에이전트(Claude Code·Codex)로 구현하고, 구현과 다른 세션이 리뷰·검증해 측정 숫자를 원본과 대조합니다.

- **역할 나누기**: 매니저 에이전트(Claude 세션)가 작업을 이슈·워크트리 단위로 나눠 지시문을 쓰고, 여러 에이전트(Claude Code·Codex)가 실행합니다. 결과는 매니저가 근거 줄을 직접 열어 확인합니다([Codex 작업 목록](docs/codex-tasks/README.md)).
- **교차 리뷰·검증**: 구현과 다른 모델·세션이 리뷰합니다. 예: H2에서는 pgvector 점수가 둘 다 0으로 떨어져 새 SQL이 틀려도 테스트가 통과한다는 지적을 다른 모델 리뷰에서 받아 Testcontainers 비교를 추가([면접 노트](docs/interview/capacity-qa.md)). 장소 추출 정답 세트는 Gemini·GPT가 같이 낸 장소만 후보로 두고 나머지는 사람이 판정([ADR 0045](docs/adr/0045-answers-from-cross-check.md)).
- **숫자 검수**: README·보고서의 측정 숫자는 근거 원문과 대조해 조건·표본 수·추정 여부를 함께 적습니다.
- **사람 승인**: 운영 배포는 사람이 승인합니다.

### 반복 작업 자동화

사람이 매번 손으로 하던 반복 일을 AI(Claude Code 플러그인)·스크립트가 정해진 절차로 대신합니다. 레포 안 기록으로 확인되는 것만 적습니다.

- **배포**: 배포 때마다 하던 빌드·전송·해시 비교·백업·재시작·UP 확인·기록 → 한 번에 실행(devflow deploy, 기록 예: [experience-notes](docs/experience-notes.md)).
- **리뷰**: PR마다 하던 리뷰 → 정확성·테스트·보안·프로젝트 규칙 4관점 동시 리뷰 뒤 지적을 코드로 다시 검증(reviewflow, 결과는 [experience-notes](docs/experience-notes.md)의 PR별 기록).
- **성능 비교**: 기능마다 하던 전후 성능 비교 → N회 측정·기준 대비 판정·개선 추천을 자동으로 남김(benchflow, [docs/bench/](docs/bench/), 예: [home-trips 추천](docs/bench/advice/home-trips-20261010.md)).
- **QA 데이터 정리**: QA·측정 뒤마다 하던 테스트 데이터 삭제·복구 → 자동 정리(qaflow, [ADR 0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md) 한계 절에 언급).
- **부하 측정**: 매번 손으로 꾸리던 격리 복제 환경 부하 측정 → 재현 스크립트로 실행하고 원본과 같이 커밋([메모리 아끼기 0단계](docs/memory-diet/00-baseline/README.md), [격리 부하 테스트](docs/monitoring/2026-11-25-load-test/README.md)).
- **위험 명령 확인**: 사람이 눈으로 보던 위험한 명령 확인 → 에이전트의 셸·파일 도구 호출을 실행 전에 검사해 막는 가드 훅([.claude/settings.json](.claude/settings.json)의 `PreToolUse`).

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

- **서버 메모리 아끼기 시리즈 — 진행 중** ([시리즈 목차](docs/memory-diet/README.md))
  - 0단계 발견: 복제(앱 0.125 CPU·가짜 외부 API·맥 arm64)에서 `MALLOC_ARENA_MAX=2`로 java RSS(프로세스가 실제로 차지한 물리 메모리) 631 → 491MiB, 사진·영상 분석이 섞인 부하는 3~10 VU(k6 가상 사용자)에서 8회 중 7회 java 종료(1회 멈춤) ([0단계 기준 측정](docs/memory-diet/00-baseline/README.md))
  - 조회만이면 같은 복제에서 50 VU까지 5xx 0이었지만, 그때 p95는 12.1초였습니다(0.125 CPU). 운영의 RSS 절감 기대치(약 25~50MiB)와 운영에서 같은 종료가 날지는 **추정**이며 아직 운영에서 확인하지 않았습니다.
  - 다음 단계는 JVM 옵션 → 풀 크기 → 무거운 작업 동시 실행 제한과 429/503 정상 거절 순서입니다.
- 격리 부하 테스트에서 나온 경로별 개선안(상세 조회 할당 줄이기, SSE 슬롯 해제, 빈 시간 추천 캐시 등): [개선안](docs/monitoring/2026-11-25-load-test/improvements.md) · [부하 테스트 보고서](docs/monitoring/2026-11-25-load-test/README.md)
- GitHub Actions로 `./gradlew build` 자동 실행

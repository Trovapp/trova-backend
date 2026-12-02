# Trova Backend

> 인스타그램·유튜브 여행 영상 링크를 공유하면, AI가 영상에 나온 장소를 뽑아 지도와 여행 일정으로 정리해 주는 서비스의 백엔드입니다.

**1GB 메모리 무료 서버 한 대**에서 **API 비용 0원**([ADR 0002](docs/adr/0002-cost-zero-free-tiers.md))으로 운영합니다. 성능 결정은 측정 기록과 원본을 레포에 남기고 링크하려 합니다.

**3줄 요약**
1. 영상 링크 → Gemini 장소 추출 → 카카오 지오코딩 → 지도·일정까지 비동기로 처리하는 Spring Boot 백엔드입니다.
2. 운영 서버에서 유튜브 봇 차단을 우회하고(22/25 성공), 힙 상한을 낮춰 섞인 부하의 조회 오류를 줄이고, 여행 상세 응답을 267 → 105ms로 줄였습니다.
3. 결정은 ADR 65건, 측정은 원본 파일까지 레포에 남겼습니다.

## 핵심 기능

| 기능 | 설명 |
|---|---|
| 영상 → 장소 자동 추출 | 자막·오디오·화면(프레임)을 Gemini에 넣어 장소를 찾고, 카카오 로컬 API로 좌표를 붙입니다(비동기 대기열) |
| 자동 일정 초안 | 저장한 장소로 동선을 고려한 초안을 만들고, 사용자가 승인해야 반영합니다([ADR 0008](docs/adr/0008-auto-draft-needs-approval.md)) |
| 일정 재구성·대안 찾기 | 빈 시간 장소 추천, 비슷한 장소 대안(pgvector 임베딩 + 개인화 점수), 말로 일정 바꾸기 |
| 함께 편집 | 공유 링크로 여행 복사·멤버 편집, SSE 실시간 전달([ADR 0046](docs/adr/0046-trip-share-link.md), [0054](docs/adr/0054-trip-change-stream.md)) |
| 운영 도구 | 관리자 조치 + 감사 기록을 한 트랜잭션으로([ADR 0026](docs/adr/0026-admin-action-atomic-audit.md)), 사용자별 무료 한도 |

<!-- 화면 이미지 자리: docs/readme/ 에 앱 화면 3~4장(공유 → 장소 목록 → 지도 → 일정)을 넣는다 -->
- 앱(Android·PWA): _스토어 링크 자리_ — 프론트엔드·앱은 별도 레포입니다.

## 핵심 숫자

세 줄 모두 **실제 운영 서버**에서 잰 값입니다. 자세한 조건은 근거 문서에 있습니다.

| 무엇을 | 기존 → 개선 | 조건 | 근거 |
|---|---|---|---|
| 유튜브 영상 분석 성공 | 봇 차단 **3/3** → **22/25** 성공 | 운영 서버, 같은 쇼츠 25개[^yt] | [2026-09-30 측정](docs/benchmarks/2026-09-30-youtube-direct-gemini.md) |
| 섞인 부하의 조회 오류(힙 상한 384 → 144MiB) | 384MiB 6회 중 4회 **38~55%** → 144MiB 4회 **0.7~15.1%** | 운영 서버, 조회 50 + 릴스 5, 회차당 약 20분[^heap] | [ADR 0040](docs/adr/0040-prod-heap-cap-144m.md) |
| 여행 상세 API 평균 응답 | 267 → **105ms** | 운영 서버, 배포 전후 사람 속도 조회 35 → 42건[^trip] | [P4 운영 전후](docs/monitoring/2026-11-19-p4-metrics/README.md) |

[^yt]: 기존 방식(yt-dlp 다운로드)은 데이터센터 IP에서 시도한 3개가 모두 봇 차단, 새 방식(Gemini에 유튜브 링크 직접 입력)은 22/25 성공. 실패 3개는 삭제 2·비공개 1로 두 방식 모두 실패.
[^heap]: 384MiB의 나머지 2회는 2~4%였습니다. 144MiB 값은 ADR 0040 재확인 2(문제 기록 #384) 기준이며, 같은 회차 조회 p95는 3.7~5.7초로 여전히 느렸습니다. "측정한 회차에서 144MiB 쪽이 일관되게 좋았다"까지가 근거입니다.
[^trip]: 부하 시험이 아니고 같은 여행·장소 수를 통제한 실험도 아닙니다. 같은 배포에서 요청당 SQL은 운영 지표로 2개입니다(바꾸기 전 5개는 로컬 테스트 값).

그 밖의 측정(인덱스 격리 실험, 빈 시간 추천, 운영 한계, GC)은 [docs/monitoring/](docs/monitoring/)과 [ADR 0037](docs/adr/0037-prod-jvm-memory-and-capacity-decisions.md)에 있습니다.

## 기술 스택

| 영역 | 사용 |
|---|---|
| 언어·프레임워크 | Java 21, Spring Boot 4.1, Spring Security(OAuth2 Google·카카오 + JWT), JPA/Hibernate, Python(분석 파이프라인) |
| DB | Supabase PostgreSQL + pgvector, Caffeine(단일 JVM 캐시) |
| 메시징 | Kafka(Aiven 무료) — 브로커 실패 시 서버 안 대기열([ADR 0021](docs/adr/0021-share-job-queue-kafka-optional.md)), SSE |
| AI | Gemini API 무료 티어(Spring AI 2 `google-genai`), LangGraph4j, yt-dlp·ffmpeg |
| 외부 API | 카카오 로컬(지오코딩), Google Places(장소 추천·사진) |
| 인프라·관측 | Oracle Cloud E2.1.Micro(1GB, Always Free) + systemd·Caddy([ADR 0005](docs/adr/0005-deploy-e2-micro-systemd.md)), Micrometer → OTLP → Grafana Cloud([ADR 0039](docs/adr/0039-direct-otlp-metrics-and-external-health-check.md)), k6 |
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
```

영상 분석 흐름: `POST /api/shares`(바로 응답) → 대기열 → Python 파이프라인(다운로드·자막·오디오·프레임 → Gemini 추출) → 지오코딩 → `GET /api/places/pending`(폴링) → `GET /api/places`.

## 주요 설계 결정 (ADR)

전체 목록: [docs/adr/README.md](docs/adr/README.md)(65건).

| ADR | 결정 | 한 줄 이유 |
|---|---|---|
| [0004](docs/adr/0004-stt-gemini-audio.md) | STT는 Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력 | 작은 서버 자원을 API와 다투지 않고, 호출 한 번으로 STT와 장소 추출 |
| [0005](docs/adr/0005-deploy-e2-micro-systemd.md) | Oracle E2.1.Micro + systemd, k3s 보류 | 무료 A1 용량을 두 달 가까이 못 얻음. 1GB에선 단일 JAR + systemd로 충분 |
| [0020](docs/adr/0020-spring-ai-for-gemini-calls.md) | Gemini 재시도는 우리 코드 한 곳에서만 | 라이브러리 재시도가 겹쳐 한 요청이 최대 15번 호출될 수 있었음 → 무료 하루 한도 보호 |
| [0021](docs/adr/0021-share-job-queue-kafka-optional.md) | 교체 가능한 대기열, 운영은 무료 Kafka | 브로커를 1GB 서버에 띄우지 않음 |
| [0043](docs/adr/0043-job-handoff-outbox-or-sweeper.md) | 저장됐지만 대기열에 없는 작업을 다시 보내기 | 저장과 전달 사이 유실 방지, 두 번 받아도 한 번만 실행 |
| [0040](docs/adr/0040-prod-heap-cap-144m.md) | 운영 힙 상한 384 → 144MiB | 부하 중 힙 확장이 서버 전체 메모리 부족으로 번지던 것을 막음 |

## 테스트와 품질

- **테스트**: JUnit 1,680개 중 1,667개 통과, 조건부 13개 건너뜀, 실패 0(2026-11-28 전체 빌드 기록). 요청당 SQL 수(Hibernate Statistics), 바꾸기 전후 JSON 동일성, pgvector SQL(Testcontainers 실제 PostgreSQL)을 테스트로 고정합니다.
- **파이프라인 정확도**: [eval/](eval/README.md)의 정답 세트로 장소 추출·일정 품질을 측정합니다([ADR 0022](docs/adr/0022-pipeline-regression-eval-evalflow.md)).
- **운영 측정 규칙**: 2026-11-04부터 운영의 약한 고정 부하 측정은 자동 중단 기준(응답 2초·오류 1%·메모리)으로만 하고 극한은 격리 복제에서 잽니다([면접 노트](docs/interview/capacity-qa.md)). 위 힙 상한 측정(조회 50 + 릴스 5)은 이 규칙 밖에서 따로 진행한 측정입니다.
- **CI**: GitHub Actions는 아직 없습니다. 커밋 전 `./gradlew build`를 로컬에서 실행합니다.

## AI 활용 개발 방식

AI 코딩 에이전트(Claude Code·Codex)로 구현하고, 구현과 다른 세션·모델이 리뷰하며 측정 숫자를 원본과 대조합니다.

- **역할 나누기**: 매니저 에이전트가 작업을 이슈·워크트리 단위로 나눠 지시하고, 결과의 근거 줄을 직접 확인합니다([Codex 작업 목록](docs/codex-tasks/README.md)).
- **교차 리뷰**: 예) H2에서는 pgvector 점수가 0으로 떨어져 틀린 SQL도 테스트를 통과한다는 지적을 다른 모델 리뷰에서 받아 Testcontainers 비교를 추가([면접 노트](docs/interview/capacity-qa.md)). 정답 세트는 Gemini·GPT가 같이 낸 장소만 후보로 두고 사람이 판정([ADR 0045](docs/adr/0045-answers-from-cross-check.md)).
- **사람 승인**: 운영 배포는 사람이 승인합니다.
- **반복 작업 자동화**(Claude Code 플러그인·스크립트):
  - 배포: 빌드·전송·해시 비교·백업·재시작·UP 확인·기록을 한 번에(devflow deploy, [experience-notes](docs/experience-notes.md)).
  - 리뷰: 주요 PR에서 정확성·테스트·보안·규칙 4관점 동시 리뷰 뒤 지적을 코드로 재검증(reviewflow).
  - 성능 비교: N회 측정·기준 대비 판정·개선 추천을 자동 기록(benchflow, [docs/bench/](docs/bench/)).
  - 부하 측정: 격리 복제 환경 측정을 재현 스크립트로 실행하고 원본과 같이 커밋([메모리 아끼기 0단계](docs/memory-diet/00-baseline/README.md)).

## 로컬 실행

필요한 것: JDK 21, Python 3, yt-dlp·ffmpeg, PostgreSQL. 비밀값은 환경 변수로만 넣습니다.

```bash
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/trova
export SPRING_DATASOURCE_USERNAME=...  SPRING_DATASOURCE_PASSWORD=...
export JWT_SECRET=...  GEMINI_API_KEY=...  KAKAO_REST_API_KEY=...  GOOGLE_PLACES_API_KEY=...
export GOOGLE_CLIENT_ID=...  GOOGLE_CLIENT_SECRET=...  KAKAO_CLIENT_ID=...  KAKAO_CLIENT_SECRET=...
export API_DOCS_ENABLED=true   # /swagger-ui.html

./gradlew build && ./gradlew bootRun
```

대기열 기본값은 서버 안 대기열이라 Kafka 없이 실행됩니다. 분석 파이프라인만 돌려 보려면 [pipeline-test/](pipeline-test/)를 봅니다.

## 배운 점

- **숫자에는 조건을 붙인다.** 장소 목록 인덱스는 격리 실험(앱·DB 각 1 CPU, 합성 16만 행, 인덱스만 빼고 넣는 ABBA 순서)에서 p95 2,793 → 56.8ms였지만, 운영(277행)에서는 차이가 없었습니다([격리 실험](docs/monitoring/2026-11-02-index-abba.md), [운영 전후](docs/monitoring/2026-11-04-prod-index.md)).
- **표본 수를 같이 적는다.** 운영 표본 약 7.7건으로 "여행 상세는 변화 없음"이라 판단했다가, 30건으로 다시 재서 352 → 259ms 개선을 확인했습니다([1단계](docs/monitoring/2026-11-18-perf-phase1/README.md)).
- **비싼 해결 전에 설정과 횟수를 본다.** GC 종류, 스왑, 힙 상한, DB 왕복 횟수처럼 되돌리기 쉬운 것부터 바꿨습니다.
- **실패와 정정도 남긴다.** "예열이 원인"이라던 틀린 판단([ADR 0040](docs/adr/0040-prod-heap-cap-144m.md))과 실패한 측정 회차도 기록에 둡니다.

## 다음 개선

- **서버 메모리 아끼기 — 진행 중**([시리즈 목차](docs/memory-diet/README.md)): 0단계 격리 복제(앱 0.125 CPU·가짜 외부 API)에서 `MALLOC_ARENA_MAX=2`로 java RSS 631 → 491MiB, 사진·영상 분석이 섞인 부하는 3~10 VU에서 8회 중 7회 java 종료. 운영 효과는 아직 확인하지 않았습니다([0단계](docs/memory-diet/00-baseline/README.md)).
- 격리 부하 테스트에서 나온 경로별 개선안: [개선안](docs/monitoring/2026-11-25-load-test/improvements.md)
- GitHub Actions로 `./gradlew build` 자동 실행

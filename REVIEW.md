# REVIEW.md — trova-backend 리뷰 기준

이 파일은 고정 🔴 경로다(바꾸는 PR은 사람이 본다). 원본 틀: taeng-agent-manager `kit/service-review/REVIEW.md`.

## 목적

인스타·유튜브 여행 영상 링크에서 AI로 장소를 뽑아 지도·일정으로 정리하는 서비스의 Spring Boot 백엔드다(분석 파이프라인 `pipeline-test/` 포함).
리뷰는 아래 규칙을 어기지 않았는지, 위험 경로(인증·관리자·DB·대기열·배포·운영 설정·비밀값)를 건드렸는지를 먼저 본다.
특히 API 비용 0원 원칙과 운영 DB·비밀값 보호를 지킨다.

## 규칙

| ID | 규칙 | 왜 |
|---|---|---|
| R-01 | 유료 API를 기본값으로 코드에 넣지 않고, 무료 티어 요청 제한을 재시도·백오프로 코드에 반영한다 | API 비용 0원 유지 — `CLAUDE.md`(비용 원칙·하지 말 것), `docs/adr/0002-cost-zero-free-tiers.md` |
| R-02 | 외부 API(Gemini·카카오·yt-dlp 등) 호출 처리는 비동기로, 연동 로직은 별도 Service 클래스로 분리한다 | 요청 스레드 보호·테스트 용이성 — `CLAUDE.md`(API 설계 원칙·코드 스타일) |
| R-03 | 영상 분석·일정 초안·재구성 시작은 `ShareJobQueue`/`DraftJobQueue`/`ReplanJobQueue`의 `enqueue`로만 넣고(직접 `process()` 호출 금지), 처리(`processNow`)는 같은 작업을 두 번 받아도 한 번만 돈다 | 대기열 전환(async/kafka)과 멈춘 작업 재전송 때 중복 처리 방지 — `CLAUDE.md`, `docs/adr/0021-share-job-queue-kafka-optional.md`, `docs/adr/0043-job-handoff-outbox-or-sweeper.md` |
| R-04 | Gemini 호출 재시도는 우리 코드 한 곳에서만 하고 라이브러리 기본 재시도는 끈다 | 재시도 중첩으로 무료 한도 소진 방지 — `CLAUDE.md`, `docs/adr/0020-spring-ai-for-gemini-calls.md` |
| R-05 | 관리자 API 조치는 `AdminActionService`로 DB 변경과 실행 감사를 함께 커밋하고, 재실행 큐 전달·정지 목록 반영은 커밋 뒤에 한다 | 조치와 감사 기록 불일치 방지 — `CLAUDE.md`, `docs/adr/0026-admin-action-atomic-audit.md` |
| R-06 | 비밀값은 환경 변수로만 읽고, 루트 `.env`는 워크트리에 복사하지 않으며 비밀값 파일을 커밋하지 않는다 | 키 노출·운영 DB 오접속 방지 — `README.md`(로컬 실행: "비밀값은 환경 변수로만 넣는다"), `.gitignore`(`.env` 제외), `CLAUDE.md`(워크트리), `docs/adr/0023-worktree-explicit-db-env.md` |
| R-07 | Supabase `public` 테이블은 RLS를 켜 두고 `anon`·`authenticated`에 권한을 다시 열지 않는다 | 앱은 백엔드만 거쳐 DB에 접근 — `docs/adr/0048-supabase-rls-lockdown.md` |
| R-08 | 기존 ADR과 부딪히는 변경은 하기 전에 사용자에게 묻고, 새 방향·정책·구조는 ADR을 추가하고 `docs/adr/README.md` 목록을 갱신한다 | 결정 기록 유지 — `CLAUDE.md`(결정과 기록), `docs/adr/0001-decision-records.md` |
| R-09 | 코드 스타일: 들여쓰기 4칸, 생성자 주입(필드 `@Autowired`는 테스트만), Lombok 금지, 요청·응답은 `record`, 새 코드에 와일드카드 import·`var` 금지, 테스트 이름은 한글 문장 | 레포의 실제 방식 유지 — `CLAUDE.md`(코드 스타일), `docs/adr/0009-code-style-as-is.md` |
| R-10 | 커밋은 `타입: 내용` 한 줄(타입은 feat/fix/docs/style/refactor/chore/perf/test, AI 서명·트레일러 없음), 브랜치는 `타입/#이슈번호-내용`, PR 본문에 `Closes #이슈번호`. 프론트엔드 코드는 이 레포에 넣지 않는다 | 레포 컨벤션 — `CLAUDE.md`(Git 컨벤션·하지 말 것) |
| R-11 | 같은 영상 분석 결과 재사용(`video_analysis_results`, `AnalysisReuseService`)은 파이프라인 출력(영상에서 뽑은 공개 정보)만 담고, 사용자 장소·메모·바로잡은 위치·바꾼 일정 순서를 복사하지 않는다. 재사용 작업도 공유 한도 1개를 쓴다 | 다른 사용자에게 개인 데이터가 넘어가는 것 방지 — `CLAUDE.md`(API 설계 원칙: "재사용은 파이프라인 출력(공개 정보)만, 사용자 장소·메모를 복사하지 않는다"), `docs/adr/0067-shared-video-analysis-reuse.md`(결정 3 사용자 데이터 경계). 한도 — `CLAUDE.md`(API 설계 원칙: "재사용 작업도 공유 한도 1개를 쓴다"), `docs/adr/0067-shared-video-analysis-reuse.md`(결정 4 한도: "링크 공유 한도(최근 7일 10개)는 재사용 작업도 똑같이 센다 — 공유 1번 = 한도 1개") |

## 검사 명령

| 무엇 | 명령 |
|---|---|
| 테스트(항상) | `./gradlew build` |
| `pipeline-test/`를 바꾸면 | `python3 -m unittest discover -s pipeline-test -p 'test_*.py'` (외부 API 호출 없이 돎) |
| `monitoring/`을 바꾸면 | `python3 -m unittest discover -s monitoring -p 'test_*.py'` (하위 폴더는 안 찾으므로 `monitoring/grafana-cloud/`를 바꾸면 `-s monitoring/grafana-cloud`로 따로) |
| `docs/bench/scripts/`를 바꾸면 | `python3 -m unittest discover -s docs/bench/scripts -p 'test_*.py'` (`test_production_queue_bench`는 `psycopg` 패키지가 있어야 import된다) |
| 린트 | 없음 |

파이썬 테스트는 CI(Actions)가 돌리지 않는다. 그 폴더를 바꾼 PR은 작업자가 위 명령을 돌리고 결과를 PR Test Plan에 적는다. 명령은 레포 문서에 쓰인 방식 그대로다(`docs/eval/grounding-review-20261101.md`, `monitoring/grafana-cloud/README.md`).

## 위험 경로

- 공통 기준은 매니저 레포의 `config/review.json`(복사본 `.github/review/review_risk.py` 안에 들어 있다). 인증(`security/`·`auth`·`jwt`·`oauth`), `deploy/`, `.sql`, `application*.yml`, `build.gradle`, `CLAUDE.md`는 공통 기준이 이미 잡는다.
- 이 레포에만 있는 위험 경로는 `.github/review-risk.json`에 더한다(더하기만 — 공통 기준을 내리지 못한다). 점수는 PR의 base(main)에 있는 파일로 계산하므로, PR에서 이 파일을 약하게 고쳐도 그 PR에는 효과가 없다.

| 경로 | 왜 위험한가 | 분류 |
|---|---|---|
| `src/main/java/com/trova/backend/admin/` | 관리자 권한 검사·조치·감사 | 민감 |
| `src/main/java/com/trova/backend/limits/` | API 동시 처리 상한·무거운 경로 제한(운영 메모리 보호) | 민감 |
| `src/main/java/com/trova/backend/queue/` | 분석·초안·재구성 대기열(중복 처리·작업 유실) | 민감 |
| `db/` | Supabase SQL(RLS·스키마 변경) | 민감 |
| `monitoring/prod_readonly_psql.py` | 운영 DB 읽기 전용 접속 도구 | 민감 |
| `.worktreeinclude` | 워크트리에 복사되는 파일(비밀값 파일 포함 가능) | 민감 |
| `src/main/java/com/trova/backend/entity/` | `ddl-auto: update`라 엔티티 변경이 배포 뒤 운영 테이블 변경이 됨 | 민감 |
| `src/main/java/com/trova/backend/push/VapidKeys.java` | 웹 푸시 VAPID 개인키를 읽음 | 민감 |
| `service/StuckJobRequeueService.java`, `service/DailyQuotaService.java`, `service/AnalysisReuseService.java` | 멈춘 작업 재전송(ADR 0043)·공유 한도·분석 결과 재사용 경계(ADR 0067, R-11) | 민감 |
| `monitoring/incident-snapshot/*.service`·`*.timer`, `monitoring/tunnel.sh` | 운영 VM systemd 유닛·운영 SSH 터널 | 민감 |
| `docs/bench/scripts/production_*.py` | 운영 서버를 대상으로 도는 측정 스크립트 | 민감 |
| `gradle/wrapper/` | 빌드 도구 버전 | 설정 |
| `monitoring/*.yml`, `monitoring/grafana*` | 운영 경보·수집 설정 | 설정 |
| `.github/dependabot.yml`, `.mcp.json` | 의존성 갱신·AI 도구 설정 | 설정 |
| `docs/adr/0023-*`, `docs/adr/0048-*` | 비밀값·DB 접근 보호 결정 | 민감 문서 |

```json
{
  "sensitive_paths": [
    "^src/main/java/com/trova/backend/admin/",
    "^src/main/java/com/trova/backend/limits/",
    "^src/main/java/com/trova/backend/queue/",
    "^db/",
    "^monitoring/prod_readonly_psql\\.py$",
    "(^|/)\\.worktreeinclude$",
    "^src/main/java/com/trova/backend/entity/",
    "^src/main/java/com/trova/backend/push/vapidkeys\\.java$",
    "^src/main/java/com/trova/backend/service/(stuckjobrequeueservice|dailyquotaservice|analysisreuseservice)\\.java$",
    "^monitoring/incident-snapshot/[^/]*\\.(service|timer)$",
    "^monitoring/tunnel\\.sh$",
    "^docs/bench/scripts/production_[^/]*\\.py$"
  ],
  "config_paths": [
    "(^|/)gradle/wrapper/",
    "^monitoring/[^/]*\\.ya?ml$",
    "^monitoring/grafana",
    "^\\.github/dependabot\\.yml$",
    "(^|/)\\.mcp\\.json$"
  ],
  "sensitive_docs": [
    "^docs/adr/0023-",
    "^docs/adr/0048-"
  ]
}
```

패턴은 소문자로 바꾼 경로(슬래시 구분)에 대한 정규식이다.

## 있었던 일

| 날짜 | PR | 무슨 일 | 배운 것 |
|---|---|---|---|
| | | | |

## 판정 기준 요약

| 등급 | 라벨 | 뜻 | 병합 |
|---|---|---|---|
| 🟢 | `risk:low` | 문서·테스트만 바꾼 PR(일반 코드는 작아도 🟠 — 공통 설정 `small_tested_green`을 켠 경우만 테스트 동반 작은 코드도 🟢) | 검증 판정 뒤 매니저가 자동 병합할 수 있음 |
| 🟠 | `risk:medium` | 일반 코드 수정(작은 것 포함), 설정, 민감 경로 새 파일 | 사람 병합(사용자가 허용하면 자동) |
| 🔴 | `risk:high` | 고정 🔴, 규칙 파일, 큰 민감 변경 | 사람 병합 |

- 판정 순서: 고정 🔴 → 민감 → 설정 → 일반 코드 → 문서·테스트.
- 고정 🔴 경로: `REVIEW.md`, `.github/workflows/`, `CODEOWNERS`, 점수 코드 복사본(`review_risk.py`), `.github/review-risk.json`.
- 규칙 파일(Claude가 읽는 `CLAUDE.md`·`.claude/`와 그것이 `@경로`로 불러오는 파일, `.claude` 링크 자체)을 바꾸면 🔴.
- Actions 라벨은 표시용이다. 매니저는 자기 판정과 라벨이 다르면 높은 쪽을 따른다.

# 결정 기록 (ADR)

"무엇을, 왜 그렇게 정했나"를 한 곳에 모은다. 한 번 정한 것을 다시 묻거나 모르고 뒤집지 않기 위해서다.

## 문서 세 곳의 역할

| 문서 | 담는 것 | 언제 쓰나 |
|---|---|---|
| `docs/adr/` (여기) | 결정과 이유, 비교한 대안, 다시 볼 조건 | 방향·정책·구조를 정할 때 |
| `docs/experience-notes.md` | 한 작업에서 무엇을 했고 무엇을 확인했나 | PR이 끝날 때 |
| `CLAUDE.md` | 지금 지켜야 할 규칙 요약 + 위 두 문서를 가리키는 링크 | 규칙이 바뀔 때 |
| `docs/superpowers/specs`, `plans` | 기능 하나의 설계와 구현 순서 | 기능을 만들기 전 |

결정이 설계 문서 안에서 나왔다면, 설계 문서는 그대로 두고 여기에는 결정만 짧게 적고 링크한다.

## 쓰는 법

- 파일: `NNNN-짧은-제목.md`, 번호는 이어서 붙인다.
- 상태: `확정` / `대기`(정했지만 아직 반영 안 함) / `대체됨 → NNNN`(뒤집을 때는 지우지 않고 새 ADR을 쓰고 여기 표시).
- 이유는 가능하면 사용자 말이나 실측 근거로 적는다.
- 에이전트는 기존 ADR과 부딪히는 변경을 하기 전에 사용자에게 결정을 바꿀지 먼저 묻는다.

```
# NNNN 제목
- 상태: 확정 · 날짜: YYYY-MM-DD · 근거: (이슈·PR·문서·사용자 말)

## 결정
## 이유
## 비교한 대안
## 다시 볼 조건
```

## 목록

| 번호 | 결정 | 상태 | 날짜 |
|---|---|---|---|
| [0001](0001-decision-records.md) | 결정 기록·작업 기록·지침의 역할 나누기 | 확정 | 2026-10-08 |
| [0002](0002-cost-zero-free-tiers.md) | API 비용 0원, 무료 티어 + 재시도 | 확정 | 2026-08 |
| [0003](0003-validate-pipeline-first.md) | 파이프라인 검증 먼저, 그다음 API·배포 | 확정 | 2026-08 |
| [0004](0004-stt-gemini-audio.md) | STT는 Whisper 셀프호스팅 대신 Gemini 오디오 직접 입력 | 확정 | 2026-08-20 |
| [0005](0005-deploy-e2-micro-systemd.md) | 배포는 Oracle E2.1.Micro + systemd, k3s는 보류 | 확정 | 2026-09 |
| [0006](0006-places-without-coordinates.md) | 좌표 없는 장소는 목록에 남기고 "위치 확인 안됨" 표시(2026-10-18 사용자가 바로잡기 보완) | 확정 | 2026-09-28 |
| [0007](0007-travel-pass-bm.md) | 수익 모델: 무료 + 여행 패스 | 대기 | 2026-10-05 |
| [0008](0008-auto-draft-needs-approval.md) | 공유하면 일정 초안까지만 자동, 여행은 승인 후 | 확정 | 2026-10-07 |
| [0009](0009-code-style-as-is.md) | 코드 스타일은 지금 쓰는 방식 유지, 포맷 전환 보류 | 확정 | 2026-10-08 |
| [0010](0010-api-docs-springdoc-local-only.md) | API 문서는 springdoc으로 자동 생성, 운영 서버에서는 끈다 | 확정 | 2026-10-08 |
| [0011](0011-context7-mcp.md) | 라이브러리 문서는 Context7 MCP로 조회, 코드 탐색 MCP는 보류 | 확정 | 2026-10-08 |
| [0012](0012-admin-dashboard-web.md) | 관리자 운영 대시보드는 웹으로, 조치는 감사 기록과 함께, AI는 무료 한도와 로컬 플러그인으로 | 확정 | 2026-10-11 |
| [0013](0013-pwa-before-app-store.md) | 앱스토어 전에는 앱(Expo) 웹 버전을 PWA로, 아이폰 링크 넣기는 단축어로 | 확정 | 2026-10-12 |
| [0014](0014-admin-actions-and-suspension.md) | 관리자 조치에 사용자 상세(가린 값)·계정 정지 추가, 조회도 기록, 멈춘 작업 정리는 빼기 | 확정 | 2026-10-12 |
| [0015](0015-prod-metrics-via-ssh-tunnel.md) | 운영 서버 지표는 서버 안에서만 열고, Mac의 Prometheus가 SSH 터널로 가져간다 | 확정 | 2026-10-13 |
| [0016](0016-pwa-web-push.md) | PWA에 표준 웹 푸시(VAPID)로 일정 초안 준비·여행 날 비 소식 알림 (0013 일부 변경) | 확정 | 2026-10-14 |
| [0017](0017-android-native-app.md) | 안드로이드는 네이티브 앱(같은 Expo 코드, EAS 빌드·Expo 푸시), 아이폰은 PWA (0013 일부 변경) | 확정 | 2026-10-14 |
| [0018](0018-android-ota-updates-eas-update.md) | 안드로이드 앱은 무선 업데이트(EAS Update, fingerprint·채널·올리기 전 서버 주소 검사)로 JS 변경을 내보낸다 | 확정 | 2026-10-15 |
| [0019](0019-admin-web-no-cloudflare-access.md) | 관리자 웹 앞의 Cloudflare Access는 붙이지 않는다, 대신 관리자 카카오 계정 2단계 인증 (0012 일부 변경) | 확정 | 2026-10-20 |
| [0020](0020-spring-ai-for-gemini-calls.md) | Gemini 호출은 Spring AI 2(google-genai)로, 재시도는 우리 코드 한 곳에서만 | 확정 | 2026-10-30 |
| [0021](0021-share-job-queue-kafka-optional.md) | 영상 분석 시작은 교체 가능한 대기열로 — 운영은 Aiven 무료 Kafka, 브로커가 안 되면 서버 안 대기열로 | 확정 | 2026-10-30 |
| [0022](0022-pipeline-regression-eval-evalflow.md) | 장소 추출 회귀 측정은 evalflow 세트로, 정답은 eval/extraction/answers.csv 한 곳에서 생성 | 일부 대체됨 → 0045 | 2026-10-31 |

| [0023](0023-worktree-explicit-db-env.md) | 워크트리 루트 DB 환경은 자동 복사하지 않고 명시적으로 준비한다 | 확정 | 2026-10-31 |
| [0024](0024-single-jvm-analysis-exclusion.md) | 단일 JVM의 중복 분석은 선행 완료를 기다린 뒤 DB 상태를 재확인 | 확정 | 2026-10-31 |
| [0025](0025-replan-admission-quota.md) | 재구성 새 접수는 기존 장소 요청 한도에 포함하고 단일 JVM에서 직렬화 | 확정 | 2026-10-31 |
| [0026](0026-admin-action-atomic-audit.md) | 관리자 DB 변경과 실행 감사는 함께 커밋하고 큐 전달은 커밋 뒤에 | 확정 | 2026-10-31 |
| [0027](0027-place-details-single-flight.md) | 같은 장소의 진행 중 상세 생성을 단일 JVM에서 공유 | 확정 | 2026-10-31 |
| [0028](0028-python-process-lifecycle.md) | 보조 Python도 소유 프로세스 종료 확인 뒤 출력·파일 처리 | 확정 | 2026-11-01 |
| [0029](0029-analysis-finalization-transaction.md) | 분석 결과 교체와 완료를 한 트랜잭션으로 저장 | 확정 | 2026-11-01 |

| [0030](0030-opening-hours-inflight-sharing.md) | 영업시간은 진행 중인 동일 조회만 공유 | 확정 | 2026-11-01 |

| [0031](0031-known-non-destination-labels.md) | 명시된 비장소 이름만 좁은 출력 점검으로 제외 | 확정 | 2026-11-01 |

| [0032](0032-monitoring-persistence-and-scrape-status.md) | 로컬 모니터링 기록을 보존하고 수집 중단을 업무 지표 0과 구분한다 | 확정 | 2026-11-01 |

| [0033](0033-analysis-stage-elapsed-metrics.md) | 영상 분석 Java 단계와 실행 시간을 결과별로 계측한다 | 확정 | 2026-11-01 |

| [0034](0034-place-list-scalar-read.md) | 장소 목록에 필요한 값만 조회하고 요청 내 URL 정규화를 공유한다 | 확정 | 2026-11-02 |
| [0035](0035-place-list-user-order-index.md) | 장소 목록 사용자·정렬 복합 인덱스 | 확정 | 2026-11-02 |
| [0036](0036-known-users-id-cache.md) | 조회 API의 사용자 존재 확인을 메모리에 기억한다 | 확정 | 2026-11-05 |
| [0037](0037-prod-jvm-memory-and-capacity-decisions.md) | 운영 java의 GC·스왑 설정과 동시 사용자 한계 판단 | 확정, 일부 대체(0040 힙, 0070 503 빠른 거절) | 2026-11-08 |
| [0038](0038-analysis-cpu-priority-and-download-concurrency.md) | 내려받기 영상 분석은 동시에 1개만 (낮은 CPU 우선순위는 운영 측정 뒤 끔), 후속 T87: 구간 안 키프레임·AAC 그대로 옮기기(4MiB 상한) | 확정, 후속 추가(2026-12-13) | 2026-11-08 |
| [0039](0039-direct-otlp-metrics-and-external-health-check.md) | 운영 지표는 서버가 직접 보내고, 서버 다운은 외부 헬스 체크로 감지한다 (alloy는 평소 끔) | 확정 | 2026-11-10 |
| [0040](0040-prod-heap-cap-144m.md) | 운영 java 힙 상한을 384MiB에서 144MiB로 낮춘다 (0037의 힙 결정을 바꿈) | 확정 | 2026-11-11 |
| [0041](0041-grafana-cloud-alert-rules-and-routing.md) | Grafana Cloud 경보는 임계값·지속 조건·최소 요청 수로 울리고, 알림 정책은 심각도별로 반복한다 | 확정 | 2026-11-11 |
| [0042](0042-host-metrics-from-proc-in-app.md) | 서버 메모리·스왑·PSI·CPU steal은 앱이 /proc에서 읽어 지표 전송에 싣는다 | 확정 | 2026-11-11 |
| [0043](0043-job-handoff-outbox-or-sweeper.md) | 작업 저장과 Kafka 전달 사이 유실 막기 — 아웃박스 대신 멈춘 작업 다시 보내기(`StuckJobRequeueService`) | 확정 | 2026-11-12 |
| [0044](0044-pwa-static-on-oracle-caddy.md) | PWA 정적 파일은 Cloudflare 대신 운영 서버 Caddy에서 내보낸다 (0013의 호스팅 부분을 바꿈 — workers.dev가 한국에서 시애틀 경로) | 확정 | 2026-11-15 |
| [0045](0045-answers-from-cross-check.md) | 장소 추출 정답에 Gemini·GPT 교차 일치분과 판정분을 넣는다 (0022의 "AI 출력을 정답으로 넣지 않는다"를 바꿈) | 확정 | 2026-11-16 |
| [0046](0046-trip-share-link.md) | 여행 읽기 전용 공유 링크 — 토큰 원문 재조회, 공개 정보 제한, IP별 분당 한도 | 0053으로 일부 대체 | 2026-11-17 |
| [0047](0047-trip-copy-from-share-link.md) | 공유 링크에서 내 여행 사본 만들기 — 공개 범위 복사, 원본 보호, 독립된 일정 (0046의 공개 API 원칙에 예외 추가) | 0053으로 일부 대체 | 2026-11-17 |
| [0048](0048-supabase-rls-lockdown.md) | Supabase public 테이블 RLS 활성화와 API 역할 권한 회수, 새 테이블 자동 보호 | 확정 | 2026-11-17 |
| [0049](0049-user-consent-records.md) | 명시 동의·약관과 방침 버전·만 14세 확인 기록, 서버는 다른 API를 차단하지 않음 | 확정 | 2026-11-17 |
| [0050](0050-memory-pressure-alert-gap-continuity.md) | 메모리 압박 경보의 짧은 계산 공백을 마지막 유효값으로 잇는다 | 승인·반영 완료 | 2026-11-18 |
| [0051](0051-personalization-finite-scores.md) | 개인화는 유한한 유사도만 평균하고 무효 최종 점수는 뒤로 정렬한다 | 확정 | 2026-11-19 |
| [0052](0052-alternative-rule-reasons.md) | 대안 장소 추천 이유를 규칙 문장으로 만들고 개인화 점수는 묶음 조회한다 | 확정 | 2026-11-20 |
| [0053](0053-trip-edit-members.md) | 여행 멤버, 공유 링크 참여와 버전 충돌 처리 | 확정 | 2026-11-21 |
| [0054](0054-trip-change-stream.md) | 여행 변경 SSE와 Kafka 전달, 브로커 장애 시 로컬 전달 | 확정 | 2026-11-21 |
| [0055](0055-space-tag-reuse.md) | 대안 찾기의 실내외 태그를 30일 재사용 | 확정 | 2026-11-25 |
| [0056](0056-conversation-card-stream.md) | 대화 카드 우선 SSE, 단일 JVM 처리 상한과 세션 잠금·pinning 회피 | 확정 | 2026-11-25 |
| [0057](0057-trip-sse-slots-gap-quota.md) | 여행 SSE의 오래된 연결 교체·종료 즉시 슬롯 반환, 빈 시간 추천 외부 검색별 차감 | 확정 | 2026-11-25 |
| [0058](0058-request-scoped-embedding-overlap.md) | 요청 범위 가상 스레드로 임베딩 HTTP 대기와 독립 작업을 겹친다 | 확정 | 2026-11-26 |
| [0059](0059-analytics-consent-and-deletion.md) | 선택 분석 동의 CAS·분리 UUID·철회와 탈퇴 삭제 대기열 | 확정 | 2026-11-26 |
| [0060](0060-ship-and-ping.md) | 서버 API 요청의 쉽앤핑 전송과 기능 지도 등록 | 확정 | 2026-11-26 |
| [0061](0061-trip-draft-admission.md) | 일정 초안 재접수의 사용자 행 잠금, 진행 중 409와 24시간 요청 키 | 확정 | 2026-11-27 |
| [0062](0062-user-list-cache.md) | 사용자별 목록 캐시, 쓰기 범위별 커밋 무효화와 동시 조회 공유 | 확정 | 2026-11-28 |
| [0063](0063-ship-and-ping-server-profile.md) | 쉽앤핑 앱 프로필, 분당 자원과 요청 수립·종료 계측 | 확정 | 2026-11-29 |
| [0064](0064-ship-and-ping-resource-batches.md) | 쉽앤핑 분당 독립 자원 배치, 상태별 재시도, 처리 중 요청과 정상 종료 | 확정 | 2026-11-29 |
| [0065](0065-place-photos.md) | 장소 상세 사진 — 해외 구글(월 900회·저장 안 함), 국내 카카오 + Gemini 거르기(링크 30일 저장) | 확정, 일부 대체(0066: 상한 거절은 503) | 2026-12-01 |
| [0066](0066-heavy-path-concurrency-limit.md) | 무거운 요청 경로별 동시 처리 상한, 넘치면 503 + Retry-After(30초)와 뒤에서 찾아 두기, 사진 축소 디코딩 배열 480KiB·한 변 16384px 상한, 새 검색은 요청 밖에서·요청은 2초까지만 기다리고 503 + Retry-After 8초(#603), 남은 메모리·힙 여유·PSI가 넉넉하면 기본 2 위로 4까지(T83, #646) | 확정 | 2026-12-03 |
| [0067](0067-shared-video-analysis-reuse.md) | 다른 사용자가 같은 영상을 공유하면 AI 분석은 한 번만 — 진행 중 합류(슬롯 안 잡음, 원본의 결정적 실패는 같은 문구로 실패·일시적 실패는 직접 분석)와 성공 결과 7일 재사용, 공개 정보만·공유 한도는 그대로 차감 | 확정 | 2026-12-03 |
| [0068](0068-admin-web-logout-and-trip-title-mask.md) | 관리자 웹 로그아웃 `POST /api/admin/logout` — 관리자별 "이 시각까지 발급된 관리자 웹 토큰 거부"(메모리, 재시작 시 사라짐 허용), 관리자 화면의 여행 제목은 `여행 #번호`로, 관리자 즉시 제외 비상 절차 | 확정 | 2026-12-03 |
| [0069](0069-admin-web-analytics-proxy.md) | 관리자 웹 지표 — 운영 서버가 관리자 인증 뒤에서 PostHog·Grafana를 읽기 전용 키(환경 변수)로 대신 조회, 응답은 로컬 관리자(trova-admin)와 같은 JSON, 10초 제한·30초 캐시·동시 요청 합류 | 확정 | 2026-12-04 |
| [0070](0070-api-admission-limit.md) | API 요청 동시 처리 상한 8개, 넘치면 먼저 온 순서로 최대 10초(대기 100개까지) 기다린 뒤 503 + Retry-After 5초(`SERVER_BUSY`), SSE·장소 사진·외부 API 대기 경로 제외, IP 한도·CORS 뒤, 환경 변수로 끔 (0037의 "503 빠른 거절 안 넣음"을 바꿈) | 확정 | 2026-12-05 |
| [0071](0071-extraction-optional-stages-and-name-check.md) | 장소 추출: 후보 재검토·검증 실패는 그 단계만 건너뛰기(재검토 제한 60초 설정값), 카카오 결과는 이름 비교로 고르기(안 맞으면 1등 + 경고), 제목·설명에 가게 단서가 있으면 "장소 아님"이어도 2차 호출, Gemini 5xx 대기 합계 30초·2차 일시 실패 시 1차 후보로 진행 | 확정 | 2026-12-09 |
| [0072](0072-external-api-connection-reuse.md) | Google Places·카카오 로컬 호출은 연결을 다시 쓰는 JDK HttpClient(HTTP/1.1, JVM 전체 유지 시간 기본 30초 그대로)로, 운영에서만 서버 시작 뒤 키 없는 `GET /`로 예열하고 24초마다 같은 요청으로 연결 유지(과금·한도 없음, 설정으로 켜고 끔) | 확정 | 2026-12-12 |
| [0073](0073-eval-address-only-location-scoring.md) | 장소 추출 평가 100개: 정답 빈칸 6개는 사용자 정답 문서의 장소로 채움('장소 없음'으로 넣은 것은 실수로 바로잡음), '장소 없음' 영상(9개)의 처리 실패도 맞음(처리 실패 칸에는 따로 셈), 주소만 정답 5개는 출력 이름의 카카오 키워드 1위 좌표가 정답 주소 좌표 200m 안이면 맞음(정답 1곳 → recall 1/1), 좌표는 캐시로 재현(캐시 없으면 '위치 채점 대기') | 확정 | 2026-12-10 |
| [0074](0074-auto-draft-pacing.md) | 자동 일정 초안은 대기열에 넣기 전 서버 메모리에 잡아 두고, 영상 분석이 0개이고 앞 자동 초안이 끝났을 때 하나씩 넣음(최대 5분 대기, 50개 넘으면 건너뜀), 잡아 둔 초안은 멈춘 작업 다시 보내기에서 제외, 재시작 시 3분 규칙으로 복구 | 확정 | 2026-12-14 |
| [0075](0075-gap-recommendation-crowd.md) | 빈 시간 추천: 같은 Google 근처 검색은 진행 중 합류(보관 없음), 한 요청의 빈 시간 검색은 동시에(서버 전체 8개 상한, 차감된 검색만 보내 0057 차감 의미 유지), 공용 입장 자리 8개 중 최대 3개를 쓰는 칸(합은 8 그대로, 차면 503 + Retry-After), 검색 줄 16개·요청당 기다림 8초 상한(넘치면 빈 후보, 남은 검색 취소), 모두 환경 변수로 끔 (0070 4항을 바꿈) | 확정 | 2026-12-16 |
| [0076](0076-read-without-transaction.md) | 읽기는 트랜잭션 없이 자동 커밋으로: 트랜잭션 밖에서 불리는 단건 조회(사용자·여행·여행 장소·동의)는 `SUPPORTS`로 COMMIT 왕복을 없애고, SQL 여러 개 읽기는 `SUPPORTS`로 연결 하나를 같이 쓴다. 쓰기 트랜잭션 안에서는 합류(0057 차감 그대로) | 확정 | 2026-12-16 |
| [0077](0077-tomcat-connection-memory.md) | Tomcat 연결 읽기·쓰기 버퍼 8KiB → 4KiB(`app.tomcat.socket-buffer-bytes`), 쉬는 연결 유지 60초 → 20초(`server.tomcat.keep-alive-timeout`). 200명 부하 힙 증가의 92%가 열린 연결 1,471개와 요청 처리기 293개(SSE 256개)의 Tomcat 버퍼였음. 스레드 수는 그대로(0037). 운영 반영 전 Caddy 상류 keepalive 15초 이하 | 제안 | 2026-12-16 |
| [0078](0078-booking-links.md) | 예약 연결: 업체 목록·링크 틀은 `GET /api/booking-links`(로그인 불필요, 하루 캐시), 제휴 번호는 환경 변수(비면 null), 장소 응답에 `domestic`(모르면 null), 초안 JSON에 `lodgingHints`(`lodging`은 그대로), 여행 장소 예약 표시(`booked_at`, `booked_by_user_id`)는 체크한 사람과 여행 주인만 풀 수 있음(403) | 제안 | 2026-12-21 |
| [0080](0080-check-then-create-row-lock.md) | "있는지 보고 만들기"는 부모 행 잠금 안에서: 여행 만들기는 여행·일차·장소를 한 트랜잭션으로, 영상 확정은 사용자 행 잠금 뒤 기존 여행 확인, 비 알림은 외부 호출 뒤 여행 행 잠금 안에서 다시 확인하고 저장, 알림 조회는 목록으로(이미 둘이어도 500 없음). 유일 제약·멱등 키는 쓰지 않고 운영 DB 변경 없음 | 확정 | 2026-12-28 |
| [0081](0081-scheduler-pool-and-queued-jobs.md) | 정기 작업 스레드 1개 → 3개(코드 설정), 날씨 확인은 따로 1스레드 실행기(겹치면 건너뜀). 멈춘 작업 다시 보내기·15분 정리는 이 서버 대기열에 실제로 있는 PENDING(`QueuedJobs`, 실행기 TaskDecorator와 Kafka 리스너가 끝나면 지움, 60분 뒤 안 믿음)을 건너뜀. 재시작으로 잃은 작업은 그대로 살림 | 확정 | 2026-12-28 |

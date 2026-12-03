# 서버 메모리 아끼기 4단계 — 동시 클릭(몰림)과 동시 영상 분석 (#599, T59)

> **운영 숫자가 아니다.** 모든 숫자는 로컬 복제(0.125 CPU, 가짜 외부 API·가짜 분석 파이썬, 맥 arm64 Docker)에서 잰다.

## 왜

- 1~3단계 부하(`01-jvm-flags/reproduce/flow.js`)는 사람마다 생각 시간을 두고 흩어 들어오는 사용자 흐름이다. 영상 공유는 세션의 5%뿐이다.
- 사용자 요구(2026-12-03): **동시 클릭과 동시 분석 부하도 반드시 잰다.** 순서는 CPU·메모리를 가장 많이 쓰는 **영상 분석부터**(같은 날 지시).
- 0단계에서 분석 파이썬(가짜 110MiB)과 사진 요청이 겹치는 순간 OOMKilled가 났다([00-baseline](../00-baseline/README.md) "세 번째 실행"). 3단계는 사진만 제한했다([03-heavy-limits](../03-heavy-limits/README.md)). 분석 쪽은 아직 잰 적이 없다.

## 조건

- 코드: 운영 반영 main `4e28c556`(이 브랜치 HEAD의 `src`·gradle이 같은지 `run_all.sh`가 확인하고, 다르면 멈춘다).
- JVM 설정: 운영 반영 c5([`03-heavy-limits/reproduce/configs/c5-c1only.env`](../03-heavy-limits/reproduce/configs/c5-c1only.env) — SerialGC·코드 캐시 80m·메타 256m·C1만·아레나 2).
- 3단계와 같은 복제 조건: 0.125 CPU(기동·예열만 1 CPU), CPU 2개 노출(`ActiveProcessorCount=2`), 컨테이너 상한 764MiB, java에만 THP 끔, `-Xmx144m`.
- 3단계 compose를 그대로 쓰고 [`reproduce/compose.override.yml`](reproduce/compose.override.yml)로 이미지 이름과 마운트 두 곳만 덮는다. 가짜 외부 API(`00-baseline/reproduce/fake_external.py`), 가짜 분석(`fake_pipeline.py`, 110MiB를 실제로 쓰고 25초), seed(3단계 `seed.sql`), 토큰(`make_tokens.py`), 스냅숏·집계 도구(3단계 `run_heavy.py`를 import)를 재사용한다.
- 대기열은 운영처럼 Kafka(`APP_QUEUE_TYPE=kafka`, 복제 안 브로커 1대). 자동 일정 초안은 끔(`AUTO_DRAFT_ENABLED=false`, 1~3단계와 같음) — **운영은 분석이 끝나면 초안 파이썬이 하나 더 뜰 수 있다**(아래 "다른 점").
- 추가 seed [`seed_burst.sql`](reproduce/seed_burst.sql): 사용자 2~100을 여행 1의 편집 멤버로 넣는다(같은 여행 몰림·공동 편집용).
- 회차는 경우마다 2회(묶음 하나를 깨끗이 띄워 2번 돈다).

## 분석 동시 실행 구조(코드에서 확인, 2026-12-03 main)

| 무엇 | 값 | 파일:줄 |
|---|---|---|
| 공유 → 대기열 | `POST /api/shares`가 작업을 저장하고 `ShareJobQueue.enqueue` | `controller/SharesController.java:122-125` |
| 운영 대기열(Kafka) 소비 | `@KafkaListener` concurrency **2**, 메시지 하나를 그 스레드에서 끝까지 처리(`processNow`) | `queue/ShareJobListener.java:24-28`, `application.yml:132` |
| 토픽 파티션 | `trova.share-jobs` 파티션 **2**, 키 = 작업 id | `queue/KafkaQueueConfig.java:29`, `queue/KafkaShareJobQueue.java:59` |
| Kafka 실패 시 대체 | 서버 안 `pipelineTaskExecutor` 코어 2·최대 4·대기 50(대기 50이 차야 3·4번째 스레드가 생김), 가득 차면 작업 지우고 503 | `config/AsyncConfig.java:40-49`, `queue/KafkaShareJobQueue.java:74-77`, `SharesController.java:126-131` |
| 분석 파이썬 | 작업 하나 = `python3 run_pipeline.py` 자식 프로세스 하나, 시간 제한 5분 | `pipeline/PipelineRunner.java:32, 99-111, 146-167` |
| 인스타그램(내려받기) 분석 | 세마포어 **1**(공정) — 유튜브는 제한 없음 | `pipeline/PipelineRunner.java:95, 123-144`, `application.yml:193` |
| 같은 작업 중복 | 작업 id 줄무늬 잠금 + 시작 상태 확인으로 한 번만 | `service/PlaceExtractionService.java:99-112` |
| 같은 영상 중복 공유 | **같은 사용자**만 막음(사용자+URL 잠금, 처리 중이면 그 작업을, 끝났으면 결과를 돌려줌). 다른 사용자가 같은 영상을 공유하면 각자 분석 | `SharesController.java:74-76, 95-121` |
| 멈춘 작업 다시 보내기 | PENDING 3분·PROCESSING 8분 넘으면 한 번 다시 보냄 | `service/StuckJobRequeueService.java:45-47` |
| 분석 뒤 파이썬 | 후보 재검토·검증 파이썬은 조건에 맞을 때만, 같은 스레드에서 차례로(가짜 카카오는 후보 1개·신뢰도 0.95라 복제에서는 안 뜸) | `PlaceExtractionService.java:319, 370` |

정리: 분석 파이썬은 **Kafka 소비 스레드 수(2)만큼** 동시에 뜬다(약 2 × 81~133MiB). 이 상한은 **개수 기준이고 메모리 기준이 아니다.** 파티션이 2개이고 키가 작업 id라, 두 작업이 같은 파티션에 들어가면 다른 소비자가 놀아도 차례로 돈다.

## 경우

### A. 동시 영상 분석 (`run_all.sh analysis`, 먼저)

| 경우 | 무엇 | 확인할 것 |
|---|---|---|
| a1·a2·a3·a5·a8 | 서로 다른 사용자가 서로 다른 영상 1·2·3·5·8개를 같은 순간에 공유(인스타그램·유튜브 번갈아) | 공유 응답, 파이썬 최대 개수·메모리, 컨테이너 최대·OOM, 모두 끝날 때까지 시간, 대기 시간 |
| dup_same_user | 한 사용자가 같은 영상을 5번 동시에 | 작업이 1개만 생기는지 |
| dup_many_users | 사용자 5명이 같은 영상을 동시에 | 작업 수(지금 코드는 5개 예상) |
| mixed_a5_flow10 | 분석 5개 + 사용자 흐름 10명(`flow.js`, 120초) | 분석 중 조회 응답 없음·5xx·p95 |

### B. 동시 클릭(몰림) (`run_all.sh click`, 그다음)

N = 10·25·50·100명이 k6 `per-vu-iterations`로 **같은 순간에** 출발한다. 몰림 10초 전부터 115초 동안 다른 사용자 한 명이 1초마다 `/api/trips`를 불러 몰림 전·중·뒤(30초 회복)를 5초 창으로 본다.

| 경우 | 무엇 |
|---|---|
| home | 사용자마다 홈 열기(8개 동시 요청) |
| trip | 모두 같은 여행(여행 1) 상세(5개 동시 요청) |
| photo_cold | 모두 같은 장소 사진, 캐시 없음(N마다 새 장소 7~10) |
| photo_warm | 모두 같은 장소 사진, 캐시 있음(장소 11, 1 CPU 동안 미리 채움) |
| coedit | 같은 여행 공동 편집: 절반은 같은 장소 메모, 절반은 순서 바꾸기. 모두 같은 버전(`If-Match`)으로 → 409·5xx, 끝난 뒤 순서가 겹치거나 비지 않았는지 DB 확인 |

home·trip·coedit은 (5xx+응답 없음) 50% 이상이면 그 경우의 더 큰 N을 건너뛴다. 사진은 앱이 살아 있는 한 끝까지 잰다.

### 기록하는 것

요청 수·응답 없음·5xx·503·409·p95, 컨테이너 메모리 최대(docker stats 5초)·OOMKilled·cgroup `oom_kill`, java RSS·파이썬 프로세스 수·메모리(`docker top` 5초, 앱 CPU를 쓰지 않음), 분석 완료·실패·대기 시간(DB `processing_jobs` + 앱 로그 "파이프라인 시작(…, 대기 Nms)"), GC 최대 멈춤·DB 연결 대기(Prometheus `jvm_gc_pause_seconds_max`·`hikaricp_connections_pending`), NMT 스냅숏(예열 뒤·끝).

## 실행

```sh
bash docs/memory-diet/04-burst/reproduce/run_all.sh analysis   # 약 60~75분(상한 100분)
bash docs/memory-diet/04-burst/reproduce/run_all.sh click      # 약 120~140분(상한 170분)
```

- 3단계(t56) 측정과 동시에 돌리지 않는다(포트 19196·19197이 같다). 로컬 서버·QA·Gemini 한도는 쓰지 않는다(가짜 외부 API).
- 원본: `raw/replica/<analysis|click>/run-<묶음>-<회차>/`(meta.json·cases.json·k6 JSON·docker-stats·procs·스냅숏·GC 로그·가린 앱 로그). 요약: [`raw/replica/summary.md`](raw/replica/summary.md)·`summary.json`.

## 결과

### A. 동시 영상 분석

| 경우 | 공유 응답(202·503·5xx) | 작업 완료·실패 | 모두 끝(초) | 대기 최장(초) | 파이썬 최대(개·MiB) | 컨테이너 최대(MiB) | OOM | GC 최대(초) | DB 연결 대기 |
|---|---|---|---|---|---|---|---|---|---|
| a1 | | | | | | | | | |
| a2 | | | | | | | | | |
| a3 | | | | | | | | | |
| a5 | | | | | | | | | |
| a8 | | | | | | | | | |
| dup_same_user | | | | | | | | | |
| dup_many_users | | | | | | | | | |
| mixed_a5_flow10 | | | | | | | | | |

### B. 동시 클릭(몰림)

| 경우 | N | 요청 | 응답 없음 | 5xx | 503 | 409 | p95(초) | 회복(초) | 컨테이너 최대(MiB) | OOM | GC 최대(초) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| home | 10·25·50·100 | | | | | | | | | | |
| trip | 10·25·50·100 | | | | | | | | | | |
| photo_cold | 10·25·50·100 | | | | | | | | | | |
| photo_warm | 10·25·50·100 | | | | | | | | | | |
| coedit | 10·25·50·100 | | | | | | | | | | |

## 발견(코드, 측정 전)

고치지 않았다. 결과를 보고 다음 단계에서 정한다.

1. **분석 동시 실행 상한은 개수(Kafka 소비자 2)뿐이고 메모리 기준이 아니다.** 파이썬 하나가 운영 실측 81~133MiB라, 2개면 최대 약 266MiB가 java 위에 더해진다. 3단계 `HeavyWorkLimiter`(사진)와 분석은 서로를 모른다 — 분석 2개와 사진 새 검색 2개가 함께 돌 수 있다. `queue/ShareJobListener.java:24`, `application.yml:132`, `limits/HeavyWorkLimiter.java`.
2. **Kafka가 실패해 서버 안 대기열로 넘어가면 동시 실행이 최대 4까지 늘 수 있다**(대기 50이 찬 뒤). 이 경로는 Kafka 소비자와 따로 돌므로 Kafka 복구 직후에는 두 경로를 합쳐 더 많이 돌 수 있다. `config/AsyncConfig.java:40-49`, `queue/KafkaShareJobQueue.java:74-77`.
3. **다른 사용자가 같은 영상을 공유하면 각자 새로 분석한다**(중복 막기는 사용자별). 같은 영상이 퍼지면 같은 분석이 사람 수만큼 돈다. `controller/SharesController.java:95-121`.
4. **장소 사진 외의 파이썬 실행(리뷰 요약·장소 태그·후보 재검토·검증)에는 동시 실행 상한이 없다.** 요청 경로(대안 찾기·장소 상세)에서 사람 수만큼 뜰 수 있다. `pipeline/JsonPythonProcessRunner.java`, `recommendation/PlaceReviewService.java:178`, `recommendation/AlternativeFinderService.java:448`.

## 운영과 다른 점

- CPU 0.125(운영 vCPU 2의 일부만 쓰도록 일부러 빡빡하게), 가짜 외부 API(지연은 고정값), 가짜 분석(110MiB·25초, 실제 yt-dlp·ffmpeg·Gemini 없음), 맥 arm64 Docker.
- 자동 일정 초안 꺼짐 — 운영은 분석이 끝나면 초안 대기열이 일하고, 초안 파이썬이 하나 더 뜰 수 있다.
- Kafka 브로커는 복제 안 1대(운영은 Aiven 무료). 파티션 수(2)·소비자 수(2)는 코드 값 그대로다.

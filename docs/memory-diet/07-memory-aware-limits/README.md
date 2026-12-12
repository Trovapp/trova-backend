# 7단계 — 남은 메모리 기준 제한 (T83)

상태: **준비만 끝남(2026-12-11, 맥)**. 본 실험(한계 측정 → 설계 → ABBA 전/후)은 아직 하지 않았다.
본 실험은 윈도우 Docker Desktop(WSL2)에서 한국 시간 01~07시에 실제 Gemini·카카오로 한다(승인 범위: Gemini 실험 전체 최대 120회, 카카오 사용, Google Places 0회).

> 시리즈 표(../README.md)의 "7 예정(OS 정리)" 줄은 이 단계와 번호가 겹친다. 본 실험 결과를 넣을 때 시리즈 표에서 번호를 정리한다(정할 것 6).

> 2026-12-12 갱신: 한계 측정(맥 Docker)이 끝났고, 그 결과로 사진 새 검색 제한을 남은 메모리 기준으로 바꿨다(아래 두 절, 자세한 설계는 [design.md](design.md)). ABBA 전/후는 아직.

## 한계 측정 (2026-12-12, 맥 Docker)

맥 Docker, 운영 JVM 옵션·CPU 0.125·메모리 상한·실제 Gemini/카카오. 원자료 `raw/limit-mac/summary.md`(매니저가 맥에서 만듦 — 이 커밋에는 없다). 아래는 요약.

| 단계 | 사용자 | 분석 완료/접수 | 분석 끝 중앙·최대(초) | 조회 성공/503 | 사진 성공/503 | 컨테이너 최대 MiB | cgroup 남은 최저 MiB | CPU(0.125 코어 대비) | OOM |
|---|---|---|---|---|---|---|---|---|---|
| u10-a1-p1 | 10 | 1/1 | 106·106 | 1107/0 | 0/2 | 546 | 306 | 65% | 0 |
| u25-a2-p2 | 25 | 1/2 | 110·110 | 2842/0 | 1/3 | 622 | 229 | 68% | 0 |
| u50-a2-p2 | 50 | 2/2 | 85·115 | 5784/0 | 0/4 | 565 | 277 | 62% | 0 |
| u50-a3-p2 | 50 | 3/3 | 71·158 | 5613/0 | 1/3 | 571 | 277 | 91% | 0 |
| u100-a3-p2 | 100 | 2/3 | 201·241 | 9668/0 | 0/4 | 588 | 259 | 155%(포화) | 0 |
| u100-a5-p2 | 100 | 4/5 | 132·284 | 11933/0 | 0/4 | 605 | 255 | 155%(포화) | 0 |

- PSI 메모리 압박 0, OOM 0, 조회 503·5xx 0.
- **메모리가 아니라 CPU가 먼저 한계**다: 남은 메모리는 최저 229MiB로 늘 넉넉했지만, 사용자 100에서 CPU가 포화되자 분석 끝 시간이 2~3배로 늘었다. 분석 동시 수를 늘려도 이득이 없다(대기열 구조는 바꾸지 않음).
- **사진 새 검색은 고정 제한이 막았다**: 거의 전부 503 `HEAVY_WORK_BUSY`. 메모리가 230~300MiB 남아 있는데도 거절했다. 정확한 조건은 [design.md 1절](design.md#1-사진-새-검색이-왜-거의-다-503이었나-코드-기준) — 기본 자리 2개를 끝나지 않은 검색(요청은 2초에 503으로 끝나도 검색은 계속 돎)과 뒤 대기열 작업이 쥐고 있어 `busy`, 자리를 받아도 0.125 CPU에서 2초 안에 못 끝나 `wait_timeout`. 둘 다 code는 `HEAVY_WORK_BUSY`라 응답으로는 구분되지 않고 `trova.heavy.rejected{reason}`로만 구분된다. 분석 중이라서 막는 조건은 없다.

## 설계 (2026-12-12)

사진 새 검색(`photoWorkLimiter`)만 바꾼다. 자세한 근거·버린 방법은 [design.md](design.md).

- 기본 자리 2개는 지금처럼 늘 준다. 그 위 **하드 상한 4**까지는 남은 메모리 **≥ 200MiB**이고 PSI memory some avg10 **≤ 1%**, PSI cpu some avg10 **≤ 50%**(잠정)일 때만 더 준다. 아니면 지금처럼 50ms 기다린 뒤 503 + Retry-After.
- 남은 메모리: cgroup `memory.max − memory.current + inactive_file`(측정의 "남은 메모리"와 같은 정의), 상한이 없으면 `/proc/meminfo` MemAvailable(운영 VM, `HostProcMetrics`와 같은 값). 값을 못 읽으면 기본 2개만 — 지금과 같다.
- 안전선 200 = 분석 파이썬 1개(약 110MiB) + 더 준 사진 2건(각 최대 30MiB 추정) + 여유 30. 측정 최저 229MiB라 측정 범위에서는 메모리 조건이 열리고, 분석이 더 겹쳐 남은 메모리가 줄면 2개로 돌아간다.
- CPU 조건을 넣은 이유: 측정에서 먼저 한계에 닿은 것이 CPU — 포화일 때 사진을 더 받으면 분석·조회만 느려진다. 값 50%는 원자료의 CPU PSI(u50 정상 vs u100 포화)를 보고 ABBA 전에 맞춘다.
- 버린 방법: 고정 개수만 늘리기(메모리가 줄 때 되돌릴 장치 없음 — 스왑 0이라 넘치면 서버 종료), CPU 기준만(죽는 위험은 메모리), 대기열(범위 밖, 요청 스레드만 붙잡음).
- 켜기·끄기: `APP_HEAVY_PHOTO_MEMORY_AWARE`(기본 `true`, `false`면 T83 전과 같음), `APP_HEAVY_PHOTO_HARD_MAX`(4), `APP_HEAVY_PHOTO_MIN_FREE_MIB`(200), `APP_HEAVY_PHOTO_MAX_MEMORY_PRESSURE`(1.0), `APP_HEAVY_PHOTO_MAX_CPU_PRESSURE`(50.0). 기본 `true`는 이 실험 브랜치에서만이고, 운영 반영은 ABBA 뒤 별도 승인.
- 볼 지표: `trova.heavy.extra{outcome}`(allow·low_memory·memory_pressure·cpu_pressure·unreadable·hard_max), `trova.heavy.max.hard`, 기존 `trova.heavy.rejected{reason}`(`busy`가 줄어야 한다. `wait_timeout`은 이 변경과 무관).

## 준비

### 무엇을 하려는가

지금 제한은 모두 **개수 기준**이다(아래 표). 영상 분석 파이썬(yt-dlp·ffmpeg)과 사진 새 검색(이미지 받기·줄이기)은 한 건이 쓰는 메모리가 크고 들쭉날쭉한데, 동시 개수만 보고 받는다.
본 실험에서는 운영과 같은 조건 + **가짜 응답 없이** 실제 외부 API로 지금 고정 제한이 어디서 무너지는지(한계) 먼저 잰다.
그 결과를 보고 남은 메모리(MemAvailable·PSI) 기준 제한을 설계하고(설계는 한계 측정 뒤), 같은 조건에서 ABBA로 전/후를 비교한다.

### 현재 제한 지점(2026-12-11 `origin/main` 2dbf178d 기준)

| 지점 | 무엇을 몇 개로 막나 | 넘치면 | 코드 위치 | 근거 |
|---|---|---|---|---|
| API 입장 | `/api/**` 동시 처리 **8**, 대기 **100**, 최대 **10초** | 503 `SERVER_BUSY` + `Retry-After: 5` | `limits/ApiAdmissionFilter.java:81-85`, `application.yml:235-241`(`APP_ADMISSION_*`) | [ADR 0070](../../adr/0070-api-admission-limit.md) |
| 사진 새 검색 | 동시 **2**(`photoWorkLimiter`), 자리 기다림 50ms, 요청은 2초까지만 기다림 | 503 + `Retry-After` 30초(대기 초과 8초) | `limits/HeavyWorkLimitsConfig.java:24-28`, `application.yml:243-255`(`APP_HEAVY_PHOTO_*`) | [ADR 0066](../../adr/0066-heavy-path-concurrency-limit.md) |
| 거절된 사진 뒤 검색 | 대기열 **4**(기다림+처리 중) | 버림(응답은 이미 503) | `photo/PhotoBackfillQueue.java:56` | ADR 0066 |
| 영상 분석 | Kafka 리스너 동시 **2**(`app.queue.kafka.concurrency`), 토픽 파티션 **2** — 파티션이 2라 리스너 값만 올려서는 3개 이상 안 됨 | Kafka에 쌓임(거절 없음) | `queue/ShareJobListener.java:24`, `queue/KafkaQueueConfig.java:26-29` | [ADR 0021](../../adr/0021-share-job-queue-kafka-optional.md), [0043](../../adr/0043-job-handoff-outbox-or-sweeper.md) |
| 분석(브로커 실패 시) | `pipelineTaskExecutor` 코어 2·최대 4·대기 50 | 대기 50 초과면 503 | `config/AsyncConfig.java:40-45`, `queue/KafkaShareJobQueue.java:18-21` | ADR 0021 |
| 영상 내려받기 | 서버 전체 동시 **1**(Semaphore) | 기다림 | `pipeline/PipelineRunner.java:56,65`(`PIPELINE_DOWNLOAD_CONCURRENCY`) | [ADR 0038](../../adr/0038-analysis-cpu-priority-and-download-concurrency.md) |
| 초안·재구성 | 리스너 동시 **1**씩 | Kafka에 쌓임 | `queue/DraftJobListener.java:24`, `queue/ReplanJobListener.java:24` | — |
| 장소별 카카오 검색 | `geocodingTaskExecutor` **8**, 대기 100 | 거절 | `config/AsyncConfig.java:107-113` | — |
| DB 연결 | Hikari 기본 **10**(설정 없음), 대기 30초 | 30초 뒤 오류 | (설정 없음) | [ADR 0037](../../adr/0037-prod-jvm-memory-and-capacity-decisions.md), 2단계 |
| Tomcat | 기본 스레드 **200**(설정 없음) | 쌓임 | (설정 없음) | ADR 0037 |
| 힙 | `-Xmx144m`, 스왑 금지 | `ExitOnOutOfMemoryError`로 종료 | 운영 `gc.conf` | [ADR 0040](../../adr/0040-prod-heap-cap-144m.md) |
| 메모리 지표 | `HostProcMetrics`가 `/proc/meminfo`(MemAvailable)·`/proc/pressure/*`(PSI)를 지표로 냄 — **제한에는 쓰지 않음** | — | `config/HostProcMetrics.java` | [ADR 0042](../../adr/0042-host-metrics-from-proc-in-app.md) |

어느 것도 남은 메모리를 보지 않는다. 메모리를 크게 쓰는 것은 분석 파이썬(동시 최대 2, 4단계 가짜 분석 기준 컨테이너 최대 655~660MiB)과 사진 새 검색(1단계·3단계 Humongous·Full GC)이다.

### 복제 조건 (본 실험)

| 항목 | 운영 | 본 실험 복제 | 앞 단계(3~6) 복제 |
|---|---|---|---|
| JAR | 운영 JAR | 운영 JAR(또는 운영 커밋으로 `build-jar`) | 커밋별 빌드 |
| JVM | `-Xmx144m -Xss256k -XX:+ExitOnOutOfMemoryError` + c5(SerialGC·코드 캐시 80m·메타 256m·C1만·`MALLOC_ARENA_MAX=2`) | 같음(`app_entry.sh` + `03-heavy-limits/reproduce/configs/c5-c1only.env`) | 같음 |
| CPU | E2.1.Micro(1/8 OCPU) | 0.125 CPU, CPU 2개 노출(`ActiveProcessorCount=2`), 기동·예열만 1 CPU | 같음 |
| 메모리 | RAM 956MiB, java 서비스 스왑 금지 | 앱 컨테이너 상한 764MiB, 스왑 0(`memswap_limit` = 상한) | 같음 |
| THP | madvise(java 큰 페이지 0) | java에만 끔(`thp_off_exec.py`) | 같음 |
| DB | Supabase, 왕복 31.5ms(2026-11-04 실측) | pgvector 0.8.1-pg17 + **toxiproxy 지연 31ms**(정수만 됨, `T83_DB_LATENCY_MS`) | 지연 없음 |
| 대기열 | Aiven Kafka, 파티션 2 | Kafka 3.9.1, 파티션 2(앱이 만듦) | 같음 |
| 분석 | 실제 yt-dlp·ffmpeg·Gemini | **실제** `pipeline-test/run_pipeline.py`(이미지에 ffmpeg·yt-dlp) | 가짜(110MiB·25초) |
| 카카오 | 실제 | **실제**(관문이 셈) | 가짜 |
| Gemini | 실제 | **실제**(관문이 세고 상한) | 가짜 |
| Google Places | 실제 | **0회**(관문이 막음, 시도 1건이면 멈춤) | 가짜 |
| 자동 초안 | 켜짐 | 기본 끔(`T83_AUTO_DRAFT`, 정할 것 2) | 끔 |

주의: toxiproxy는 패킷마다 지연을 넣어 트랜잭션 안 문장은 지연을 2~3번 받는다([T82 기록](../../monitoring/2026-12-11-gap-latency/README.md) 45·175줄). 운영보다 DB 대기가 조금 길게 나올 수 있다.

### 파일 (`reproduce/`)

| 파일 | 하는 일 |
|---|---|
| `compose.yml` | db·toxiproxy·kafka·관문(gate)·앱·Prometheus·k6. 가짜 외부 API·가짜 분석 없음. 앱 `/etc/hosts`로 Gemini·Google·카카오 이름만 관문에 보냄 |
| `Dockerfile` | temurin 21 JDK + python3 + ffmpeg + yt-dlp(`YT_DLP_VERSION`으로 운영과 맞춤, 비우면 최신) |
| `app_entry.sh` | 관문 인증서를 Java truststore·파이썬 CA 묶음에 더한 뒤 운영 JVM 옵션으로 java 실행 |
| `egress_gate.py` | 관문: TLS를 끝내고 요청마다 세서 Gemini 상한·Google 차단·카카오 집계. 누적은 `state/ledger.json` |
| `t83_safety.py` | 한국 시간 창, 비밀값 파일 이름 확인, 단계 몫, 우회 의심 판단(도커 없이 시험) |
| `run_t83.py` | 실행기: 기동·seed·예열·단계·감시·긴급 멈춤·표본·결과(`results.json`·`summary.md`) |
| `run_all.sh` | 윈도우 Git Bash 진입점(`preflight`·`build-jar`·`smoke`·`limit`·`abba`·`report`·`down`) |
| `t83.js` | k6: 조회 사용자(운영 부하 화면 목록) + 실제 국내 장소 사진 새 검색. Google을 부르는 화면은 뺌 |
| `seed_t83.sql` | 사용자 300·여행(1·3단계 모양, 장소에 Google ID 없음)·실제 국내 장소 40곳 |
| `urls.txt` | 국내 공개 영상 40개(릴스 26 + 쇼츠 14) |
| `plans/*.json` | `smoke`(분석 없음)·`limit`(한계 찾기 6단계)·`abba`(전/후 4회) |
| `secrets.env.example` | 비밀값 예시(`secrets.env`는 gitignore) |
| `test_t83_safety.py` | 안전장치 단위 시험 |

### 안전장치

**1. Gemini 상한(기본 120, 단계별로 더 작게)** — 어디서 세나: **관문(`egress_gate.py`)이 HTTP 요청 하나하나를 보내기 직전에** 센다.
- 왜 DB가 아니라 관문인가: 복제 DB `api_call_logs`는 호출 1건을 한 줄로 남기고 파이썬 재시도 횟수(`attempts`)는 칸이 없어 실제 요청보다 적게 센다. 또 기록은 호출이 끝난 뒤에 생겨 "넘기 전에 멈춤"이 안 된다.
- 어떻게: 앱 컨테이너의 `extra_hosts`가 `generativelanguage.googleapis.com`을 관문 IP(10.83.0.53)로 보낸다. 관문은 복제 전용 인증서(이틀짜리, 실행이 끝나면 임시 폴더와 함께 지움)로 TLS를 끝내고, 몫이 남았으면 실제 Gemini로 그대로 보내 실제 응답을 돌려준다. 몫이 없으면 보내지 않고 403을 준다 — 파이썬 분석은 403을 재시도하지 않으므로(`extract_places.py:399-403`) 그 자리에서 실패로 끝난다. 가짜 성공 응답은 없다.
- 상한 두 겹: 실험 전체 누적(`state/ledger.json`, 회차·컨테이너가 바뀌어도 이어짐) < 전체 상한, 그리고 지금 단계 사용 < 단계 몫. 전체 상한은 `GEMINI_GLOBAL_CAP`으로 **줄이기만** 되고 120을 넘기면 코드가 120으로 자른다(`APPROVED_GEMINI_MAX`). 단계 몫 기본값은 0이라 기동·예열·쉬는 시간·단계 사이에는 Gemini가 하나도 나가지 않는다.
- 단계 몫 = 분석 수 × `gemini_per_analysis`(5) + 사진 수 × `gemini_per_photo`(2). 실행기는 단계 몫 ≤ 남은 전체 몫일 때만 단계를 시작한다.
- 참고 근거: 운영 r26(릴스 5개 + 조회)에서 Gemini 기록 16줄(추출 2단계 10 + 자동 초안 5 + 검증 1, 재시도 별도) — 자동 초안을 끄면 분석당 약 2~3회.

**2. Google 0회** — 세 겹.
- 앱: `GOOGLE_PLACES_API_KEY`는 실제 키가 아닌 자리값, `APP_PHOTOS_GOOGLE_MONTHLY_CAP=0`. k6는 Google을 부르는 화면(여행 장소 상세·빈 시간 추천·대안 장소·저장 장소 사진)을 부르지 않고, 사진은 국내 장소만 쓴다(국내는 카카오 경로).
- 관문: `places.googleapis.com`·`maps.googleapis.com`은 절대 보내지 않는다. 한 건이라도 오면 관문이 정지 상태가 되어 이후 Gemini도 모두 거절한다.
- 감시(`run_t83.py` Watchdog, 3초마다): 관문의 Google 시도 수가 늘거나 관문이 정지면 **즉시 멈춤** — 관문 정지 → k6 REST로 부하 멈춤 → 앱 컨테이너 `docker kill`(진행 중인 분석 파이썬도 같이 끝남). 안전 사유로 멈추면 다음 회차로 넘어가지 않는다.

**3. 한국 시간 01~07시 밖에서는 분석 부하를 시작하지 않음** — `t83_safety.kst_window_ok`(UTC 기준으로 계산해 호스트 시간대와 무관).
- 실행 시작: 기동(15분) + 첫 단계 최대 시간이 07:00 전에 끝나야 시작한다.
- 단계마다: 단계 최대 시간 + 3분이 07:00 전에 끝나야 그 단계를 시작한다. 아니면 건너뛰고 끝낸다.
- 감시: 단계 중 07:00이 지나면 즉시 멈춤. 연기 시험(`smoke`)은 Gemini를 쓰지 않아 시간 제한이 없다.

**4. 키는 환경 변수로만** — `reproduce/secrets.env`(gitignore, 예시 `secrets.env.example`만 커밋)에 `GEMINI_API_KEY`·`KAKAO_REST_API_KEY` 두 이름만 둔다. 다른 이름이 있으면(예: 실수로 넣은 Google 키) 실행기가 시작하지 않는다. compose `env_file`로 앱에만 들어가고, 실행기는 이름·빈 값만 확인하며 값을 출력·기록하지 않는다. 관문은 헤더·쿼리를 기록하지 않는다(파이썬은 키를 `x-goog-api-key` 헤더로 보냄). `docker compose config`는 값을 펼치므로 문법 확인은 `config --quiet`로만 한다. 연기 시험은 카카오 줄만 임시 파일로 옮기고 Gemini 키는 자리값을 준다.

**5. 우회 감지** — 관문은 이름 기반이라 IP 직접 호출이나 다른 이름은 막지 못한다. 그래서 감시가 15초마다 복제 DB `api_call_logs`의 gemini 줄 수가 관문이 본 요청 수(보냄+거절)보다 많으면 "관문 우회 의심"으로, 성공한 Google 기록이 1줄이라도 있으면 즉시 멈춘다.

남는 위험: 관문을 우회한 호출은 감지(멈춤)만 되고 그 1건은 막지 못한다(지금 코드의 Gemini 호출은 모두 `generativelanguage.googleapis.com` 한 이름). 관문이 거절한 분석은 실패로 남아 결과에 섞인다(결과의 `gemini_blocked`로 구분).

### 결과에 모으는 것 (`raw/<이름>/results.json` 단계 행, `summary.md` 표)

- 부하: 조회·사진 각각 성공·503·5xx·응답 없음(30초 시간 초과)·기타, p95·최대, `Retry-After` 수.
- 분석: 접수·완료·실패·미완료, 접수→완료 시간(최소·중앙·최대), 작업별 오류 문구.
- 메모리(앱 컨테이너 cgroup, 5초 표본): 사용 최대, `memory.peak`, **남은 메모리 최저**(상한 − 사용 + `inactive_file`, 운영 MemAvailable에 해당하는 근사값), PSI memory some/full avg10 최대와 멈춘 시간 합, CPU PSI, OOM(`memory.events` oom_kill·`OOMKilled`·앱 종료), java RSS·파이썬 수·RSS 합·ffmpeg 수.
- CPU: 평균 코어 사용, 제한(throttled) 비율.
- 참고(뜻이 다름): Docker VM 전체 `MemAvailable`·PSI — 운영 VM 값과 같지 않다.
- 외부 호출: 관문 기준 Gemini 보냄·거절(파이썬/java 구분)·카카오·Google, 복제 DB `api_call_logs` 공급자별.
- Prometheus: 상태별 요청 수, 입장 거절 사유, 사진 제한 거절, Hikari 대기.
- 단계 판정: OOM·앱 종료, 5xx, 응답 없음 20% 초과, 분석 미완료 중 하나면 실패. `limit`은 첫 실패 단계에서 멈춘다(그 위는 Gemini 낭비).

### 본 실험 순서·명령 (윈도우 Git Bash, 레포 루트에서)

0. 사전(낮에 해도 됨, Gemini 0):
   - `cp docs/memory-diet/07-memory-aware-limits/reproduce/secrets.env.example docs/memory-diet/07-memory-aware-limits/reproduce/secrets.env` 후 두 키를 채운다(키는 운영 `.env`가 아니라 실험용으로 받은 값 — 정할 것 1).
   - `bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh preflight` — 도커·남은 컨테이너·비밀값 이름·관문 누적·계획 몫·compose 문법.
   - `python docs/memory-diet/07-memory-aware-limits/reproduce/test_t83_safety.py` — 안전장치 단위 시험.
   - JAR: 운영 JAR를 받거나 `bash .../run_all.sh build-jar <운영 커밋> prod` → `docs/memory-diet/07-memory-aware-limits/state/jars/prod.jar`.
   - `bash .../run_all.sh smoke docs/memory-diet/07-memory-aware-limits/state/jars/prod.jar` — 분석 없음, 조회 3명 + 사진 3건. 끝 줄에 `Gemini 보냄 0 … Google 0, 카카오 n → 통과`가 나와야 한다.
1. 한계 찾기(01:00 이후 시작, 최대 약 2시간 40분):
   `bash .../run_all.sh limit docs/memory-diet/07-memory-aware-limits/state/jars/prod.jar limit-r1`
   - 단계: 사용자·분석·사진 (10·1·1) → (25·2·2) → (50·2·2) → (50·3·2) → (100·3·2) → (100·5·2). 단계 몫 합 102(실제 사용 예상 약 50~60).
2. 결과를 보고 남은 메모리 기준 제한을 설계한다(ADR 추가, 사용자 결정). `src/`는 이때 고친다.
3. ABBA(다른 밤 권장, 01:00 이후 시작, 최대 약 2시간):
   `plans/abba.json`의 단계 값을 한계 바로 아래로 바꾼 뒤 `bash .../run_all.sh abba <전 JAR> <후 JAR> abba-r1`.
   회차 몫 14 × 4 = 56 — 한계 찾기에서 쓴 만큼 빼고 남은 몫이 모자라면 마지막 회차는 시작하지 않는다.
4. `bash .../run_all.sh report <이름>`으로 요약을 다시 만들 수 있다. 정리: `bash .../run_all.sh down`(이 프로젝트만).
- 시간 창 예외(사용자가 승인한 경우만): `T83_WINDOW_OVERRIDE="<승인 사유>" bash .../run_all.sh abba ...` — 01~07시 검사(시작·단계·감시)만 통과하고 로그·`results.json` meta·`summary.md`에 `시간 창 예외: <사유>`를 남긴다. Gemini 상한·Google 차단·우회 감지는 그대로. 2026-12-12 낮 ABBA는 사용자 승인("지금 이용자가 적어 괜찮다")으로 이 예외를 쓴다.
- 같은 시간에 QA·다른 측정·배포·윈도우 에뮬레이터를 돌리지 않는다(Gemini 하루 한도는 운영과 공유, 메모리 측정이 흔들림).
- 포트 127.0.0.1의 19280·19283·19284·19287을 쓴다(앞 단계 19196·19197과 겹치지 않음).

### 맥에서 한 확인 (2026-12-11)

- 외부 호출: **Gemini 0·Google 0·카카오 0**(맥에서는 컨테이너·외부 API를 하나도 띄우거나 부르지 않았다).
- compose 문법 검사·연기 시험: **하지 못함**. 이 작업자(Orca 워커)의 명령 가드가 `docker` 실행과 새 파이썬 파일 실행을 사람 확인 대상으로 막았고, 이 워크트리에는 카카오 키(`pipeline-test/.env`)가 없으며, 연기 시험에는 JAR 빌드도 필요하다. 윈도우에서 본 실험 전 낮에 `preflight`(compose `config --quiet` 포함)·단위 시험·`smoke`를 먼저 돌린다(위 순서 0).
- 단위 시험(`test_t83_safety.py`): 같은 이유로 맥에서 실행하지 못했다. 매니저에게 대신 실행을 물었으나 답이 없어 건너뛰었고, 윈도우에서 순서 0에 처음 돌린다(통과 전에는 `limit`·`abba`를 시작하지 않는다).
- 정리하면 이 준비의 코드는 **한 번도 실행되지 않았다**. 윈도우 순서 0(`preflight` → 단위 시험 → `smoke`)이 첫 실행이며, 거기서 나오는 오류는 본 실험 전에 고친다.

### 아직 정하지 않은 것

설계(남은 메모리 기준 제한의 모양·임계값)는 **한계 측정 뒤**에 정한다. 그 전에 정할 것:
1. 실험용 키: Gemini 키를 운영과 같은 키로 쓸지(하루 한도를 운영과 공유 — 01~07시라 영향 작음) 따로 받을지. 카카오도 같음.
2. 자동 초안: 운영처럼 켤지(분석당 Gemini +1, 단계 몫 `gemini_per_analysis`를 6으로) 끌지(기본 끔).
3. 몫 나누기: 한계 찾기 102 / ABBA 56(합 158 > 120 — 실제 사용이 몫보다 작다는 가정). 한 밤에 둘 다 할지, 한계 찾기 뒤 남은 몫으로 ABBA 단계 값을 줄일지.
4. 남은 메모리를 어떤 값으로 볼지: 운영은 VM 하나라 `/proc/meminfo` MemAvailable = 서버 남은 메모리지만, 복제(Docker)에서는 `/proc`가 Docker VM 전체 값이다. 제한 코드가 cgroup(`memory.max − memory.current`, `memory.pressure`)을 먼저 보고 없으면 `/proc`를 보게 할지 — `HostProcMetrics`(ADR 0042)와 같은 자리에서 읽을지.
5. yt-dlp 버전: 운영 서버 버전으로 고정할지(`YT_DLP_VERSION`, 매니저가 운영에서 읽어 줌) 최신으로 둘지. 인스타 릴스가 집 IP에서 막히면 쇼츠 비율을 올릴지.
6. 시리즈 번호: "7 OS 정리(예정)"와 겹침 — 이 단계를 7로 두고 OS 정리를 8로 미룰지.

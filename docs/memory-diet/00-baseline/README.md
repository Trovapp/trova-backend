# 0단계 — 기준 측정 (2026-12-02, #587)

[시리즈 목차](../README.md) · 원본: [운영 읽기](raw/prod/) · [복제 측정](raw/replica/) · [재현 도구](reproduce/run_all.sh)

운영 서버는 **읽기만** 했다(설정 변경·재시작·배포·운영 DB 쓰기·운영 부하 없음). 부하는 맥의 격리 복제에서만 걸었고, 외부 API는 가짜 서버로 바꿔 비용·무료 한도를 쓰지 않았다.

## 핵심 발견 — 사진 API가 몇 개만 겹쳐도 java를 죽일 수 있다

첫 복제 실행(2026-12-02 14:31~14:41)에서 **두 회차 모두 예열(1 CPU, 10 VU) 시작 2~17초 만에 앱이 죽었다.** 5xx나 429/503이 아니라 프로세스 종료였다.

- 회차 2: `HttpClient-3-Worker-0: Retried waiting for GCLocker too often allocating 345150 words`(약 2.6MiB) → `Terminating due to java.lang.OutOfMemoryError: Java heap space`(exit 3). 직전 GC 로그에서 힙 144MiB 중 **큰 배열(Humongous) 영역이 68MiB**였다.
- 회차 1: 같은 Humongous 증가 + Full GC 10번 뒤, 컨테이너 상한 659MiB를 넘어 커널이 강제 종료(OOMKilled, exit 137). 기동 직후 RSS가 이미 594MiB였다.
- 원인 경로: 사진 API(`PlacePhotoController.java:53`)가 요청 스레드에서 **동시 개수 제한 없이** 이미지를 최대 12장 받는다(`KakaoPhotoSelector.java:94`). 한 장을 받는 동안 바이트 전체(앱 상한 4MiB, `ImageFetcherImpl.java:35`)를 `ByteArrayOutputStream`에 모으는데, 이게 G1에서 Humongous 객체가 된다. 몇 개 요청만 겹쳐도 144MiB 힙이 찬다.
- 조건 탓이 섞인 부분: 가짜 이미지가 3.2MiB로 큰 편이었고, 예열이 10 VU 동시 시작이었으며, 컨테이너가 CPU 10개를 봤다. 그래서 재실행은 사진 600KiB(본 측정)와 3.2MiB(이 발견 재확인)로 나누고, CPU 2개만 보이게 하고, 예열을 3 VU로 바꿨다.
- 운영도 같은 코드·같은 힙 144MiB다. 큰 사진이 걸린 장소 몇 곳을 여러 사람이 동시에 열면 같은 일이 날 수 있다(사진 API는 2026-12-01 출시, 아직 운영 OOM 기록은 없음).
- 원본: [첫 실행 기록](raw/replica-attempts/2026-12-02-1431-first-run/)(GC 로그·가려진 앱 로그·스냅숏).
- 두 번째 실행(15:25~15:34, 사진 600KiB·3.2MiB, 3 VU 예열)도 세 회차 모두 **예열 35초 안팎에 컨테이너 OOM(exit 137)**, 자바 OOM 로그는 0건이었다.
  이번에는 힙이 아니라 **컨테이너 전체**가 찼다. 기동 직후 이미 RSS 594~602MiB였고, cgroup이 상한 659MiB에 60번 닿았다(`memory.events max 60`).
  여기에 예열의 영상 공유가 띄우는 분석 파이썬(110MiB)과 사진 요청이 더해지자 넘쳤다.
  복제 java가 운영(16시간 뒤 526~538MiB)보다 기동만으로 60MiB 이상 큰 것은 조건 차이다. 맥 arm64 Docker, JDK 21.0.13(운영 21.0.12), NMT 자체 약 8MiB 등이 섞였다.
  NMT 밖(RSS − NMT)이 복제 144MiB로 크다. 그래서 세 번째 실행은 먼저 보정 회차로 이 차이를 재서 상한에 더한다(아래 B "복제 조건").
  원본: [두 번째 실행 기록](raw/replica-attempts/2026-12-02-1525-second-run/).

→ **3단계 1순위**: 사진 동시 처리 제한, 이미지를 힙에 통째로 올리지 않기, 넘치면 사진 없이 또는 503 + `Retry-After`(아래 C·D).

## 한눈 요약

| 항목 | 값 | 어디서 |
|---|---|---|
| 운영 java RSS | **526MiB** (7일 최대 536MiB) | 운영 `/proc`, Grafana 7일 |
| └ 힙 / 메타스페이스 / 코드 캐시 / 스레드 | 144 / **167** / 58(예약 240) MiB / 88개(7일 최대 256개) | 운영 `jcmd`(읽기 전용 명령) |
| 운영 서버 여유 메모리 | 102~133MiB (7일 최저 72MiB) | `free -m`, Grafana |
| 운영 스왑 사용 | 111~114MiB (7일 최대 200MiB), java는 0(`MemorySwapMax=0`) | `swapon`, `/proc/<pid>/status` |
| 운영 p95 (7일, SSE 제외) | 2.03초 | Grafana |
| 운영 5xx (7일) | 50건 / 요청 53.7만 — 부하와 무관(아래) | Grafana, 운영 로그 |
| 복제 영역별 메모리(NMT) | ⏳ 측정 중 | 복제 |
| 복제: 오류 없이 버틴 최대 사용자 | ⏳ 측정 중 | 복제 |
| 복제: 처음 망가진 지점과 방식 | ⏳ 측정 중 | 복제 |

## A. 운영 기준값 (읽기만, 2026-12-02 05:04 UTC)

### 메모리가 어디에 있나

- 서버 전체 956MiB = **java 526MiB** + 여유(available) 133MiB + 그 밖 298MiB(다른 프로세스·커널·페이지 캐시 중 돌려받기 어려운 몫).
  java 밖의 큰 것: multipathd 27MiB, journald 22MiB, caddy 21MiB, iscsid 13MiB, snapd 12MiB, gomon 11MiB, fail2ban 11MiB, 커널 회수 불가 slab 59MiB.
- java RSS 526MiB 중 **힙은 144MiB(27%)뿐**이다. 나머지 약 380MiB가 힙 밖이다.
  - 메타스페이스 167MiB(클래스 메타데이터, used 165MiB) — 힙보다 크다.
  - 코드 캐시 사용 58MiB(JIT로 만든 기계어. 예약은 240MiB지만 실제 쓴 만큼만 RSS).
  - 스레드 88개(`-Xss256k`): Tomcat 12, Kafka 관련 12, HttpClient 선택기 9, 스케줄러·GC·JIT 등.
  - 나머지(GC 자료구조·malloc 아레나·직접 버퍼 등)는 운영에서 NMT를 켜지 않아 나누지 못했다 → 복제에서 잰다.
- JVM 실제 옵션: `-Xmx144m -Xss256k -XX:+ExitOnOutOfMemoryError -XX:+UseG1GC` + GC 로그(drop-in `gc.conf`), `MemorySwapMax=0`, JDK 21.0.12.
  JVM이 계산한 값: `CICompilerCount=2`, `ConcGCThreads=1`, `ReservedCodeCacheSize=240MiB`.
- 기동 138초, 기동 중 Full GC 1번(144→52MiB, 0.58초). 그 뒤 GC 725번: p50 7.8ms, p95 160ms, 최대 578ms. 평소 GC 직후 힙 74MiB.

원본: [운영 읽기 결과](raw/prod/2026-12-02-prod-readonly.txt), [GC·재시작](raw/prod/2026-12-02-prod-gc-restarts.txt)

### 최근 7일 (Grafana Cloud, 2026-11-25 05:00 ~ 12-02 05:00 UTC)

![운영 7일](img/prod-grafana-7d.png)

| 지표 | 7일 값 | 메모 |
|---|---|---|
| 요청 / 5xx | 537,519 / 50 | 5xx는 아래 두 가지뿐 |
| 429 | 45 (SSE 27, 빈 시간 추천 15, 공유 2, 상세 1) | 사용자별 한도·SSE 슬롯 — 의도한 거절 |
| `probe_success` 평균 | 99.2% | 외부 헬스 체크 |
| GC 멈춤 최대 | 1.49초 (11-27 06:30 UTC) | |
| java RSS 최대 / 서버 여유 최저 / 스왑 최대 | 536 / 72 / 200 MiB | |
| live 스레드 최대 | 256 (11-30 02:15 UTC) | Tomcat 최대 200 + 나머지 |
| DB 연결 사용 최대 / 대기 최대 | 10(풀 전부) / **120** (11-27 13:45~14:45 UTC) | 풀이 꽉 차 120개 요청이 줄 섬. 원인 작업 기록 없음 |
| p95 (7일 합산, SSE 제외) | 2.03초 | |

**운영 5xx 50건은 부하와 무관하다.**
- `/api/_test/fail` 30건: 알림 시험용 API(#554)가 일부러 낸 500.
- `/api/places` 500 20건: 2026-11-30 07:13~07:22 UTC, `limit=-1`이 `PlacesController.recent`의 `subList`에 들어가 `IllegalArgumentException: fromIndex(0) > toIndex(-1)`. 이전 빌드(PID 1267758)이며 **#573에서 이미 400으로 수정됨**(`PlacesController.java:156`). 원본: [운영 로그 발췌](raw/prod/2026-12-02-prod-5xx-places-limit.txt).

## B. 복제에서 메모리 내역과 과부하 때 동작

⏳ 복제 측정(`reproduce/run_all.sh`) 결과로 채운다.

### 복제 조건

| 항목 | 값 | 근거 |
|---|---|---|
| 앱 CPU | 0.125 (기동·예열만 1 CPU) | 2026-11-25 도구와 같음 |
| 앱 메모리 상한 | **659MiB + 보정, 스왑 없음** | 956MiB − java 밖이 실제로 쓰는 298MiB(위 A). 스왑 없음은 운영 `MemorySwapMax=0`과 같다. 분석 파이썬도 이 안에서 돈다(운영도 같은 서비스 cgroup) |
| 상한 보정 | 659 + max(0, 복제 RSS − 운영 RSS 538) | 같은 JAR·옵션인데 복제 java가 기동만으로 운영보다 크다(두 번째 실행 594~602MiB). 상한 1200MiB·무거운 일 없는 예열 뒤 쉼 상태의 복제 RSS로 차이를 재서 더한다([calib_limit.py](reproduce/calib_limit.py)). 운영 538MiB는 16시간 모든 요청을 받은 뒤 값이라 차이를 작게 잡는 쪽(복제에 불리 = 보수적)이다 |
| 아레나 비교 | 보정 회차 2개: glibc 기본값 / `MALLOC_ARENA_MAX=2` | NMT 밖 메모리가 malloc 아레나 탓인지 가린다. 1단계 후보 근거도 된다 |
| JVM 옵션 | 운영과 같음 + `-XX:ActiveProcessorCount=2`(운영 vCPU 2) + **복제에만** `-XX:NativeMemoryTracking=summary`, 가짜 서버 인증서 신뢰 | NMT 자체가 수 MiB를 쓴다 |
| DB·Kafka | 로컬 pgvector 17·Kafka 3.9.1 (운영은 Supabase·Aiven) | DB 왕복 지연은 운영보다 짧다 |
| 데이터 | 합성 사용자 300, 여행 300, 사진용 국내 장소 20,000 | 운영 데이터 없음 |
| 한도 | IP 한도 끔, 사용자별 하루·주간 한도 크게, 초안 자동 생성 끔 | 부하 발생기가 IP 하나·사용자 300명이라 한도가 먼저 막으면 서버 한계를 못 본다 |

### 가짜 외부 API

앱이 부르는 실제 호스트 이름(`generativelanguage.googleapis.com`, `places.googleapis.com`, `dapi.kakao.com`)을 compose 네트워크 별칭으로 가짜 서버([fake_external.py](reproduce/fake_external.py))에 돌렸다.
앱 컨테이너는 internal 네트워크에만 있어 실제 인터넷으로 나갈 수 없다. TLS는 실행 때마다 만드는 자체 서명 인증서를 복제 JVM만 신뢰한다.
가짜 서버 대역은 `198.51.100.0/24`(문서용 주소)다 — 사진 받기의 내부 주소 차단(`ImageFetcherImpl.isPublicAddress`)을 그대로 통과시키려고 사설 대역을 피했다.

| 외부 호출 | 가짜 응답 | 지연 | 근거 |
|---|---|---|---|
| 카카오 키워드 검색 | 입력 이름 그대로 1건(서울 좌표) | 175ms | 2026-11-25 실측 174.85ms |
| 카카오 이미지 검색 | 1200×900 이미지 30건 | 200ms | 추정 |
| 이미지 받기 | PNG 1200×900, 파일 크기 600KiB(본 측정) / 3.2MiB(큰 사진 회차), 실제로 디코딩·축소됨 | 150ms | 추정 — 블로그 사진 보통 크기 / 앱 상한 4MiB 안의 큰 사진 |
| Gemini 사진 고르기 | `{"picks":[0,1,2]}` | 3초 | Gemini 텍스트 실측 평균 6초보다 짧게(이미지 판단 짧은 답) — 추정 |
| Gemini 임베딩 | 768차원 | 300ms | 추정 |
| 영상 분석 파이썬 | [fake_pipeline.py](reproduce/fake_pipeline.py): 110MiB 쓰고 25초 뒤 장소 4곳 | — | 운영 분석 중 파이썬 RSS 81~133MiB, 분석 중앙값 26초 |

### 부하

동시 사용자(VU)마다 요청 → 1초 쉼. VU 10 → 25 → 50 → 100 → 150 → 200 → 300 → 400, 단계 60초, 요청 시간 초과 60초.
섞는 비율(추정): 여행 상세 40%, 여행 목록 15%, 장소 목록 15%, 메모 수정 15%, **사진 12%**(카카오 검색 + 이미지 최대 12장 받기·축소 + Gemini), **영상 공유 3%**(Kafka → 분석 파이썬).
예열은 1 CPU·3 VU·150초이고, 무거운 일 없이 조회·메모만 한다(두 번째 실행에서 예열 중 사진·공유로 죽어 단계 부하까지 못 갔다).
본 측정은 같은 조건으로 2회 반복했다. 큰 사진 회차는 예열에 사진을 넣는다.
본 측정 두 번 모두 첫 단계도 못 버티면, 조회·메모만으로 단계 부하를 거는 대체 회차로 최소 기준값을 남긴다.
docker stats는 기동부터 5초마다 남긴다.

## C. 1~3단계 후보와 기대 효과

⏳ 복제 NMT 숫자로 근거를 채운다. 지금은 운영 숫자 근거만 적는다.

| 단계 | 후보 | 근거 숫자 | 기대 효과 | 조심할 점 |
|---|---|---|---|---|
| 1 | 코드 캐시 상한(`-XX:ReservedCodeCacheSize=64m`), 필요하면 `-XX:TieredStopAtLevel=1` | 코드 캐시 사용 58MiB(최대 59), profiled 37MiB | 상한은 RSS 변화 적음(안전장치). C1만 쓰면 profiled 몫 약 30MiB↓ | C1만 쓰면 CPU·지연 증가 → 같은 부하로 비교 |
| 1 | malloc 아레나 제한(`MALLOC_ARENA_MAX=2`) | RSS − (힙+메타+코드) ≈ 155MiB 중 NMT로 안 잡히는 몫 | ⏳ | 효과는 복제 NMT vs RSS 차이로 판단 |
| 1 | GC 바꾸기(Serial) 또는 G1 자료구조 줄이기 | ⏳ NMT GC 영역 | ⏳ | GC 멈춤 시간 비교 필수 |
| 1 | 메타스페이스: 안 쓰는 자동 설정·라이브러리 끄기 | 메타스페이스 167MiB, 클래스 공간 21MiB | 클래스 수에 비례 | 상한(`MaxMetaspaceSize`)만 걸면 OOM 위험 — 사용량 자체를 줄여야 |
| 2 | Tomcat 최대 스레드 200 → 예: 40 + 대기열 상한 | 운영 7일 스레드 최대 256 | 스레드 스택·스레드별 버퍼 | 줄이면 몰릴 때 대기 — 3단계 거절과 같이 |
| 2 | HttpClient 하나로 묶기 | 선택기 스레드 9개(`HttpClient-N-SelectorManager`) | 스레드 약 8개↓ | |
| 2 | DB 연결 대기 시간 30초 → 짧게 | 운영 대기 최대 120개, 풀 10 모두 사용 | 응답 없음 대신 빠른 503 | |
| **3 (1순위)** | 사진 API: 동시 처리 제한 + 이미지를 힙에 통째로 올리지 않기(받는 즉시 줄여 읽거나 크기 제한을 낮춤) + 넘치면 사진 없이/503 + `Retry-After` | 첫 실행에서 예열 2~17초 만에 힙 OOM·컨테이너 OOM(Humongous 68MiB/힙 144MiB). 요청당 이미지 최대 12장 × 최대 4MiB | 프로세스 종료를 없앰(가장 큰 위험) | 사진이 늦게 뜨거나 빠질 수 있음 — 앱은 빈 목록이면 사진 칸을 숨긴다 |
| 3 | 영상 분석 파이썬 동시 1개(메모리 여유 기준) | Kafka 동시 2, 파이썬 1개 81~133MiB | 최대 약 130MiB↓ | 분석 대기 늘어남 |

## D. 사람이 몰려도 5xx 대신 정상 거절(429/503 + `Retry-After`)로 가려면 막을 곳

| # | 곳 | 지금 동작 | 바꿀 방향 |
|---|---|---|---|
| 1 | DB 연결 대기 — `src/main/resources/application.yml:21`(Hikari 기본값: 풀 10, 대기 30초), 처리기 없음 | 30초 기다린 뒤 `SQLTransientConnectionException` → **500**. 운영 7일 대기 최대 120 | 대기 시간을 짧게 + `CannotGetJdbcConnectionException`을 503 + `Retry-After`로(`TaskRejectionHandler.java:18` 옆) |
| 2 | Tomcat 요청 줄 — `application.yml:8`(최대 스레드·accept-count 기본값) | 200개가 바쁘면 연결이 쌓여 클라이언트 시간 초과(**응답 없음**) | 동시 처리 상한을 두고 넘치면 즉시 503(필터에서 세마포어) |
| 3 | 사진 — `PlacePhotoController.java:53` → `KakaoPhotoSelector.java:94`(이미지 받기 최대 12번), `ImageDownscaler.java:34`, `KakaoPhotoSelector.java:122`(Gemini) | 요청 스레드에서 동시 개수 제한 없이 이미지를 통째로 힙에 받음 → **힙 OOM으로 java 종료**(첫 복제 실행 2회 모두) | 동시 N개 넘으면 사진 없이(빈 목록) 또는 503 + `Retry-After`, 이미지는 스트림으로 줄여 읽기 — **가장 먼저** |
| 4 | 영상 분석 — `application.yml:132`(Kafka 동시 2), `PipelineRunner.java:123`(다운로드만 1개 제한) | 파이썬 2개가 힙 밖 메모리 약 260MiB까지 | 메모리 여유를 보고 시작, 아니면 대기열에 남김(이미 Kafka에 있음) |
| 5 | 작업 거절 — `TaskRejectionHandler.java:20` | 503, **`Retry-After` 없음** | 헤더 추가 |
| 6 | 하루 한도 — `QuotaExceededHandler.java:17` | 429, **`Retry-After` 없음** | 한국 자정까지 초 |
| 7 | 목록 대기 — `UserListReads.java:65`, `:68`, `:80` | 503, `Retry-After` 없음 | 헤더 추가 |
| 8 | SSE·대화 슬롯 — `TripStreams.java:73`, `:79`, `:84`, `EventTickets.java:25`, `ConversationStreams.java:54` | 429, `Retry-After` 없음 | 헤더 추가(운영 7일 SSE 429 27건) |
| 9 | 로그인 교환·관리자 — `AuthController.java:56`, `:68`, `AdminGuard.java:47` | 429, `Retry-After` 없음 | 헤더 추가(낮은 우선) |
| 참고 | `IpRateLimitFilter.java:51`, `TripShareLinkController.java:128`, `TripMemberController.java:37`, `TripDraftController.java:127` | 이미 `Retry-After` 있음 | 이 방식에 맞춘다 |

## 재현 방법

```bash
bash docs/memory-diet/00-baseline/reproduce/run_all.sh   # 약 60~75분, 상한 LIMIT_MIN=120
```

- 운영 읽기: `ssh … 'free -m; swapon --show; vmstat 1 5; ps …; cat /proc/<pid>/status; jcmd <pid> GC.heap_info; jcmd <pid> VM.flags; jcmd <pid> Compiler.codecache'`(쓰기·멈춤 명령 없음, NMT 안 켬).
- Grafana 7일: [prod_grafana_7d.py](reproduce/prod_grafana_7d.py)(키는 `~/.trova-grafana.env`에서 읽고 출력하지 않음).
- 표·차트: [report_memdiet.py](reproduce/report_memdiet.py)(저장된 원본만 읽음).

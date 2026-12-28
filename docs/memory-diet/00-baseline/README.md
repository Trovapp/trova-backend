# 0단계 — 기준 측정 (2026-12-02, #587)

[시리즈 목차](../README.md) · 원본: [운영 읽기](raw/prod/) · [복제 측정](raw/replica/) · [재현 도구](reproduce/run_all.sh)

운영 서버는 **읽기만** 했다(설정 변경·재시작·배포·운영 DB 쓰기·운영 부하 없음). 부하는 맥의 격리 복제에서만 걸었고, 외부 API는 가짜 서버로 바꿔 비용·무료 한도를 쓰지 않았다.

## 핵심 발견 — 복제에서는 사진 API가 몇 개만 겹쳐도 java가 죽었다

> **조건**: 아래 결론은 모두 맥의 격리 복제에서 잰 것이다 — 앱 CPU 0.125(기동·예열만 1 CPU), 외부 API(카카오·Gemini)는 가짜 서버, 맥 arm64 Docker·THP `always`.
> VU는 "요청 → 1초 쉼"을 되풀이하는 가상 사용자라 실제 사용자 수와 같지 않다.
> 운영(vCPU 2, 실제 외부 API 응답)에서 같은 VU에 같은 일이 난다는 근거는 없다. 운영에 대한 문장은 모두 추정이다.

첫 복제 실행(2026-12-02 14:31~14:41)에서 **두 회차 모두 예열(1 CPU, 10 VU) 시작 2~17초 만에 앱이 죽었다.** 5xx나 429/503이 아니라 프로세스 종료였다.

- 회차 2: `HttpClient-3-Worker-0: Retried waiting for GCLocker too often allocating 345150 words`(약 2.6MiB) → `Terminating due to java.lang.OutOfMemoryError: Java heap space`(exit 3). 직전 GC 로그에서 힙 144MiB 중 **큰 배열(Humongous) 영역이 68MiB**였다.
- 회차 1: 같은 Humongous 증가 + Full GC 10번 뒤, 컨테이너 상한 659MiB를 넘어 커널이 강제 종료(OOMKilled, exit 137). 기동 직후 RSS가 이미 594MiB였다.
- 원인 경로: 사진 API(`PlacePhotoController.java:53`)가 요청 스레드에서 **동시 개수 제한 없이** 이미지를 최대 12장 받는다(`KakaoPhotoSelector.java:94`). 한 장을 받는 동안 바이트 전체(앱 상한 4MiB, `ImageFetcherImpl.java:35`)를 `ByteArrayOutputStream`에 모으는데, 이게 G1에서 Humongous 객체가 된다. 몇 개 요청만 겹쳐도 144MiB 힙이 찬다.
- 조건 탓이 섞인 부분: 가짜 이미지가 3.2MiB로 큰 편이었고, 예열이 10 VU 동시 시작이었으며, 컨테이너가 CPU 10개를 봤다. 그래서 재실행은 사진 600KiB(본 측정)와 3.2MiB(이 발견 재확인)로 나누고, CPU 2개만 보이게 하고, 예열을 3 VU로 바꿨다.
- 운영도 같은 코드·같은 힙 144MiB다. 큰 사진이 걸린 장소 몇 곳을 여러 사람이 동시에 열면 같은 일이 날 수 있다(**추정** — 운영에서 재현하지 않았다. 사진 API는 2026-12-01 출시, 아직 운영 OOM 기록은 없음).
- 원본: [첫 실행 기록](raw/replica-attempts/2026-12-02-1431-first-run/)(GC 로그·가려진 앱 로그·스냅숏).
- 두 번째 실행(15:25~15:34, 사진 600KiB·3.2MiB, 3 VU 예열)도 세 회차 모두 **예열 35초 안팎에 컨테이너 OOM(exit 137)**, 자바 OOM 로그는 0건이었다.
  이번에는 힙이 아니라 **컨테이너 전체**가 찼다. 기동 직후 이미 RSS 594~602MiB였고, cgroup이 상한 659MiB에 60번 닿았다(`memory.events max 60`).
  여기에 예열의 영상 공유가 띄우는 분석 파이썬(110MiB)과 사진 요청이 더해지자 넘쳤다.
  복제 java가 운영(16시간 뒤 526MiB, `ps` RSS 538072kB)보다 기동만으로 60MiB 이상 큰 것은 조건 차이다. 맥 arm64 Docker, JDK 21.0.13(운영 21.0.12), NMT 자체 약 8MiB 등이 섞였다.
  NMT 밖(RSS − NMT)이 복제 144MiB로 크다. 그래서 세 번째 실행은 먼저 보정 회차로 이 차이를 재서 상한에 더한다(아래 B "복제 조건").
  원본: [두 번째 실행 기록](raw/replica-attempts/2026-12-02-1525-second-run/).
- 세 번째 실행(17:05~17:47, 상한 보정 752MiB)에서는 섞인 부하(사진·공유 포함)가 **세 회차 모두 첫 단계 10 VU를 못 넘겼다**. main-2와 bigphoto-1은 OOMKilled, main-1은 상한 직전(770MiB)에서 `jcmd`도 응답하지 않아 멈췄다(종료는 확인 못 함).
  실제 측정은 752MiB로 했다. 보정 계산이 운영 RSS를 538(kB를 1000으로 나눔)로 넣은 오류가 있어, 바른 값(525.5MiB)이면 상한은 약 764MiB다 — **실제 측정은 약 12MiB 빡빡한 조건**이었다. 세 회차의 최고점이 770~781MiB(docker stats)라 764MiB에서도 결과가 같았을 가능성이 높지만, 다시 재지 않았으므로 추정이다.
  이번에는 힙이 아니었다. 사진 600KiB에서 Humongous는 0~1영역이었다.
  쉼 상태 컨테이너 약 690MiB 위에 영상 분석 파이썬(가짜 110MiB)이 뜨고, 사진 요청 여러 개가 카카오 연결 시간 초과(0.125 CPU)로 붙잡혀 있는 동안 메모리가 30초 만에 645→781MiB로 올랐다.
  → 메모리를 가장 크게 흔드는 것은 **무거운 일 두 가지(사진, 영상 분석 파이썬)가 겹치는 순간**이다. 둘 다 동시 개수를 메모리 기준으로 막아야 한다(C 3단계).

## 한눈 결론 (모두 복제 조건: 0.125 CPU, 가짜 외부 API, 맥 arm64)

1. **복제에서는 java 종료(5xx보다 나쁨)가 먼저 왔다.**
   - 사진·영상 분석 같은 무거운 일을 섞은 회차는 **3~10 VU에서 끝났다. 8회 중 7회 프로세스 종료, 1회 멈춤**이다.
     첫 실행 2회는 10 VU 예열에서, 두 번째 실행 3회는 3 VU 예열에서 종료했다. 세 번째 실행은 10 VU에서 2회 종료(OOMKilled), 1회(main-1)는 상한 직전 770MiB에서 멈췄다.
   - 기전에 0.125 CPU에서 사진 요청이 카카오 TLS 연결을 못 끝내고 붙잡힌 것이 들어 있다. 운영(vCPU 2, 실제 카카오)에서 같은 VU에 죽는다는 근거는 없다. 무거운 일의 동시 개수 제한이 없는 것은 운영도 같아 위험은 있다고 본다(추정).
   - 조회·메모만이면 50 VU까지 5xx 0이다.
2. **복제에서 조회만 늘리면 DB 연결 줄이 먼저 막혔다.**
   - 100 VU에서 응답 없음, 150 VU에서 클라이언트 집계 500 39건이 났다(서버 5xx는 150 VU 단계 100건, 회차 전체 로그 106건). 500은 모두 Hikari 연결 대기 30초 초과였다.
   - 메모리는 버텼다(최대 681MiB).
3. **메모리 1순위 후보는 malloc 아레나다.**
   - 복제에서 `MALLOC_ARENA_MAX=2` 하나로 java RSS가 631→491MiB(−140MiB)로 줄었다.
   - 단, 복제는 THP가 `always`라 부풀려진 값이다. 운영 기대치는 약 25~50MiB로 추정하고(B-1), 운영 전후로 확인한다.

→ **3단계 1순위**: 사진 동시 처리 제한, 이미지를 힙에 통째로 올리지 않기, 넘치면 사진 없이 또는 503 + `Retry-After`(아래 C·D).

## 한눈 요약

| 항목 | 값 | 어디서 |
|---|---|---|
| 운영 java RSS | **526MiB** (7일 최대 536MiB) | 운영 `/proc`, Grafana 7일 |
| └ 힙 / 메타스페이스 / 코드 캐시 / 스레드 | 144 / **167** / 58(예약 240) MiB / 88개(7일 peak 최대 256개) | 운영 `jcmd`(읽기 전용 명령) |
| 운영 서버 여유 메모리 | 133MiB (2026-12-02 05:05 UTC 읽기 시점, 7일 최저 72MiB) | `free -m` available, Grafana |
| 운영 스왑 사용 | 111~114MiB (7일 최대 200MiB), java는 0(`MemorySwapMax=0`) | `swapon`, `/proc/<pid>/status` |
| 운영 p95 (7일, SSE 제외) | 2.03초 | Grafana |
| 운영 5xx (7일) | 50건 / 요청 53.7만 — 부하와 무관(아래) | Grafana, 운영 로그 |
| 복제 영역별 메모리(NMT, 예열 뒤 쉼) | 힙 144 / 클래스·메타 144 / 코드 48 / GC 40 / 스레드 8 / 기타(심볼 등) 72 = NMT 460MiB, **NMT 밖 170MiB**, RSS 631MiB | 복제 보정 회차 |
| 복제: `MALLOC_ARENA_MAX=2` | RSS 631→**491MiB**, NMT 밖 170→31MiB, 컨테이너 700→548MiB(같은 예열) | 복제 보정 회차 2개 |
| 복제: 오류 없이 버틴 최대 VU | 조회·메모만: **50 VU**(p95 12.1초, 0.125 CPU) / 사진·공유 섞음: 10 VU 미만 | 복제 |
| 복제: 처음 망가진 지점과 방식 | 섞음: **3~10 VU에서 끝남 — 8회 중 7회 java 종료**(힙 OOM 1, 컨테이너 OOM 6), 1회 상한 직전 멈춤. 조회만: 100 VU 응답 없음 6, 150 VU **500 39건(DB 연결 대기 30초 초과)**·응답 없음 65(서버 5xx: 150 VU 단계 100, 회차 전체 로그 106) | 복제 |
| 정상 거절(429/503) | 모든 회차 0건 — 과부하 때 정상 거절 경로가 없다 | 복제 |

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

![운영 7일](img/prod-grafana-7d.svg)

| 지표 | 7일 값 | 메모 |
|---|---|---|
| 요청 / 5xx | 537,519 / 50 | 5xx는 아래 두 가지뿐 |
| 429 | 45 (SSE 27, 빈 시간 추천 15, 공유 2, 상세 1) | 사용자별 한도·SSE 슬롯 — 의도한 거절 |
| `probe_success` 평균 | 99.2% | 외부 헬스 체크 |
| GC 멈춤 최대 | 1.49초 (11-27 06:30 UTC) | |
| java RSS 최대 / 서버 여유 최저 / 스왑 최대 | 536 / 72 / 200 MiB | |
| 스레드 peak 최대(`jvm_threads_peak_threads`) | 256 (11-30 02:15 UTC) | Tomcat 최대 200 + 나머지. live 15분 최대는 255(csv) |
| DB 연결 사용 최대 / 대기 최대 | 10(풀 전부) / **120** (11-27 13:45~14:45 UTC) | 풀이 꽉 차 120개 요청이 줄 섬. 원인 작업 기록 없음 |
| p95 (7일 합산, SSE 제외) | 2.03초 | |

**운영 5xx 50건은 부하와 무관하다.**
- `/api/_test/fail` 30건: 알림 시험용 API(#554)가 일부러 낸 500.
- `/api/places` 500 20건: 2026-11-30 07:13~07:22 UTC, `limit=-1`이 `PlacesController.recent`의 `subList`에 들어가 `IllegalArgumentException: fromIndex(0) > toIndex(-1)`. 이전 빌드(PID 1267758)이며 **#573에서 이미 400으로 수정됨**(`PlacesController.java:156`). 원본: [운영 로그 발췌](raw/prod/2026-12-02-prod-5xx-places-limit.txt).

## B. 복제에서 메모리 내역과 과부하 때 동작

세 번째 실행(2026-12-02 17:05~17:47, 커밋 2ec65d7) 결과다. 회차별 표: [summary.md](raw/replica/summary.md)(원본 [summary.json](raw/replica/summary.json)·[summary.csv](raw/replica/summary.csv)·`run-*/`).

### B-1. 복제 java 메모리는 어디에 있나 (NMT)

![NMT](img/replica-nmt.svg)

| 시점(보정 회차, 상한 1200MiB) | RSS | NMT 합계 | NMT 밖 | 힙 | 클래스·메타 | 코드 | GC | 스레드 | 기타 | AnonHugePages |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 기동 직후, glibc 기본값 | 589 | 440 | 149 | 144 | 135 | 30 | 40 | 7 | 70 | 354 |
| 예열 뒤 쉼, glibc 기본값 | **631** | 460 | **170** | 144 | 144 | 48 | 40 | 8 | 72 | 364 |
| 기동 직후, `MALLOC_ARENA_MAX=2` | 454 | 438 | 16 | 144 | 135 | 29 | 40 | 7 | 70 | 212 |
| 예열 뒤 쉼, `MALLOC_ARENA_MAX=2` | **491** | 460 | **31** | 144 | 144 | 50 | 41 | 8 | 72 | 220 |

(MiB. "기타" = 심볼 49 + NMT 자체 8 + 내부·모듈 등.) 회차 간 차이: 기동 직후 RSS 578~589, 예열 뒤 쉼 631~634(사진 예열 회차만 658)로 5회 모두 비슷했다.

- **NMT 안(JVM이 아는 몫)은 아레나 설정과 상관없이 460MiB로 같다.** 차이는 전부 NMT 밖(glibc malloc 아레나)에서 났다(170→31MiB).
- 복제 환경: arm64, glibc 2.43, 온라인 CPU 10개(보이는 CPU 2개), **THP `[always]`**. 운영 java는 AnonHugePages 0이다.
  THP가 아레나의 64MiB 영역을 큰 페이지로 채워 복제의 NMT 밖 몫을 부풀린 것으로 본다(추정). 복제 RSS가 운영보다 컸던 이유도 이것이다.
- 운영 추정: 운영 RSS 526(525.5)에서 같은 영역들(힙 144, 메타스페이스 167, 코드 58, GC·스레드·심볼 약 120)을 빼면 NMT 밖은 약 37MiB, 영역 추정 오차를 넣어 **약 25~50MiB**다. 운영에서 아레나를 줄여 얻을 수 있는 것도 이 범위로 본다. NMT를 운영에서 켜지 않아 추정이다.
- 운영보다 작게 잡힌 것: 메타스페이스 committed(`GC.heap_info` 기준, 클래스 공간 포함)가 복제 쉼 141MiB, 운영 167MiB다. 운영은 16시간 동안 더 많은 기능 경로를 탔다.

### B-2. 사진·공유를 섞으면 3~10 VU에서 java가 끝났다 — 예열 3 VU에서 종료 3회, 10 VU에서 종료 4회·멈춤 1회 (복제: 0.125 CPU, 가짜 외부 API)

![컨테이너 메모리 추이](img/replica-memory-timeline.svg)

| 회차 | 상한 | 결과 | 무엇이 올렸나(docker stats 5초·앱 로그) |
|---|---|---|---|
| main-1 | 752MiB | 10 VU 40초쯤 컨테이너 770MiB. `jcmd`가 60초 안에 응답하지 않아 도구가 멈춤 | 693→771MiB(30초) |
| main-2 | 752MiB | 10 VU에서 **OOMKilled**(exit 137). 요청 83 중 응답 없음 10, 30초 넘음 9 | 17:24:46 영상 분석 시작(파이썬) → 사진 요청 7개가 카카오 연결 시간 초과로 붙잡힘 → 645→781MiB(30초) |
| bigphoto-1 | 752MiB | 예열(사진 포함)에서 이미 상한에 28번 닿음 → 10 VU에서 **OOMKilled**. GC 최대 19.3초 | 690→777MiB, 프로세스 수 86→111 |

- 첫 실행(사진 3.2MiB, 10 VU 예열)은 **힙 OOM**(Humongous 68MiB)이었다. 세 번째 실행(사진 600KiB)은 힙 Humongous 0~1영역으로, **컨테이너 메모리**가 넘쳤다.
  둘 다 무거운 일의 동시 개수 제한이 없어서 생겼다.
- 상한 752MiB는 보정 계산의 단위 오류로 바른 값(약 764MiB)보다 약 12MiB 낮다(아래 "복제 조건"). 세 회차 모두 764MiB도 넘는 770~781MiB(docker stats)까지 올랐으므로 결과는 같았을 것으로 보지만 추정이다.
- 운영으로 옮기면(추정): java 526MiB + 분석 파이썬 81~133MiB = 607~659MiB다. 서비스 몫 659MiB(A)에 닿는다. 분석 하나와 사진 몇 개가 겹치면 운영도 여유가 없다.
- 0.125 CPU에서는 사진 요청이 TLS 연결을 못 끝내(카카오 `Connect timed out`) 오래 붙잡힌다. 그동안 받은 이미지와 스레드가 메모리를 쥐고 있다. 운영 vCPU 2에서는 덜하겠지만 동시 개수 제한이 없는 것은 같다.

### B-3. 조회·메모만이면 50 VU까지 5xx 0, 이후 DB 연결 줄에서 막힌다

![단계 부하](img/replica-stages.svg)

| VU | 요청 | p95 | 500 | 응답 없음(60초) | 30초 넘음 | 컨테이너 최대 | 스레드 | DB 대기 최대 | GC 최대 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10 | 319 | 2.8초 | 0 | 0 | 0 | 658MiB | 63 | 1 | 1.4초 |
| 25 | 450 | 12.3초 | 0 | 0 | 0 | 667MiB | 79 | 3 | 0.9초 |
| 50 | 481 | 12.1초 | 0 | 0 | 0 | 673MiB | 104 | 16 | 1.0초 |
| 100 | 417 | 36.0초 | 0 | 6 | 42 | 677MiB | 153 | — | 1.3초 |
| 150 | 403 | 60.0초 | **39** | **65** | 184 | 681MiB | 217 | 최대 132(로그) | — |

- **150 VU 500 39건의 예외는 모두 DB 연결 대기 초과다.** 앱 로그(`run-light-1/app-log-masked.txt.gz`)에서 `HikariPool-1 - Connection is not available`을 포함한 줄은 407줄이고, `waiting` 값은 6~132로 퍼져 있다. 최대값 줄 원문:
  `HikariPool-1 - Connection is not available, request timed out after 30195ms (total=10, active=10, idle=0, waiting=132)`
  이것이 `DataAccessResourceFailureException`·`CannotCreateTransactionException`으로 바뀌어 처리기 없이 500이 된다.
  429·503은 0건이다. Hikari 로그 키워드는 1,293줄, `SQLTransientConnectionException` 147건이다(줄 수는 `app-log-counts.json`의 grep 기준).
- 서버 로그의 5xx(`API 오류 status=5`)는 **회차 전체 106건**이고, 로그 시각으로 나누면 100 VU 단계(17:41:36~17:43:51) 6건, **150 VU 단계(17:43:51~17:45:54) 100건**이다. 150 VU 단계만 보면 클라이언트 집계 500 39 + 응답 없음 65 = 104와 비슷하다. 응답 없음 상당수는 클라이언트 60초 시간 초과 뒤에 서버가 낸 500으로 보인다(추정).
- 메모리는 버텼다. 컨테이너 최대 681MiB, cgroup이 상한에 13번 닿았지만 페이지 캐시를 돌려받아 살았다. 스레드는 73→217개로 늘었고, NMT 스레드 영역은 8→30MiB였다.
- **지연은 메모리와 따로 봐야 한다.** 10 VU에서 이미 p95 2.8초다. 앱 CPU가 0.125(운영 vCPU 2의 일부만 쓰는 2026-11-25 도구 조건)라 CPU 탓이 크다.
  운영 7일 p95는 2.03초다. 이 표의 지연 숫자는 "복제 조건에서의 상대 비교"로만 쓴다.

### 복제 조건

| 항목 | 값 | 근거 |
|---|---|---|
| 앱 CPU | 0.125 (기동·예열만 1 CPU) | 2026-11-25 도구와 같음 |
| 앱 메모리 상한 | **659MiB + 보정, 스왑 없음** | 956MiB − java 밖이 실제로 쓰는 298MiB(위 A). 스왑 없음은 운영 `MemorySwapMax=0`과 같다. 분석 파이썬도 이 안에서 돈다(운영도 같은 서비스 cgroup) |
| 상한 보정 | 659 + max(0, 복제 RSS − 운영 RSS 525.5) | 같은 JAR·옵션인데 복제 java가 기동만으로 운영보다 크다(두 번째 실행 594~602MiB). 상한 1200MiB·무거운 일 없는 예열 뒤 쉼 상태의 복제 RSS로 차이를 재서 더한다([calib_limit.py](reproduce/calib_limit.py)). 운영 525.5MiB는 16시간 모든 요청을 받은 뒤 값이라 차이를 작게 잡는 쪽(복제에 불리 = 보수적)이다 |
| 실제 적용한 상한 | **752MiB** (바른 값 약 764MiB보다 약 12MiB 빡빡함) | 세 번째 실행의 보정은 운영 RSS를 538(538072kB ÷ 1000)로 넣어 +93 → 752MiB였다([calib-limit.json](raw/replica/run-calib-default-1/calib-limit.json)). 바른 값 538072 ÷ 1024 = 525.5MiB면 복제 630.6 − 525.5 = +105.1 → 약 764MiB(스크립트는 올려서 765)다. 스크립트는 고쳤고, 측정은 다시 하지 않았다 |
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

순서는 "위험이 큰 것 먼저, 같은 단계 안에서는 코드 변경 없이 되는 것 먼저"다. 각 단계는 이 문서의 숫자를 전으로 두고 같은 도구로 후를 잰다.

| 단계 | 후보 | 근거 숫자 | 기대 효과 | 조심할 점 |
|---|---|---|---|---|
| **1 (1순위)** | malloc 아레나 제한(`MALLOC_ARENA_MAX=2`, systemd drop-in 환경 변수 하나) | 복제 RSS 631→491MiB, NMT 밖 170→31MiB, NMT 안은 460 그대로(B-1) | 복제 −140MiB. 운영은 THP 차이로 **약 25~50MiB 범위 추정** | 복제 THP `always` 때문에 부풀려진 값이다. 운영 적용 전후 RSS로 확인한다. 아레나가 줄면 malloc 잠금 경합이 늘 수 있어 p95를 같이 본다 |
| 1 | 코드 캐시 상한(`-XX:ReservedCodeCacheSize=64m`), 필요하면 `-XX:TieredStopAtLevel=1` | 코드 캐시 운영 58MiB(최대 59), 복제 쉼 48~50MiB | 상한은 RSS 변화 적음(안전장치). C1만 쓰면 profiled 몫 약 30MiB↓ | C1만 쓰면 CPU·지연 증가 — 0.125 CPU 복제에서 이미 p95가 큼 |
| 1 | GC 자료구조 줄이기(Serial GC 비교 또는 G1 영역 크기) | NMT GC 영역 40~42MiB(힙 144MiB의 28%) | Serial이면 수십 MiB↓(추정) | GC 멈춤 비교 필수(복제 GC 최대 0.9~1.4초, 운영 7일 최대 1.49초) |
| 1 | 메타스페이스: 안 쓰는 자동 설정·라이브러리 끄기 | 운영 167MiB, 복제 쉼 141MiB(클래스 2.6만 개) | 클래스 수에 비례 | 상한(`MaxMetaspaceSize`)만 걸면 OOM 위험 — 사용량 자체를 줄여야 |
| 2 | DB 연결 대기 시간 30초 → 짧게(예: 3~5초) + 처리기에서 503 | 복제 150 VU **500 39건 전부 Hikari 30초 대기 초과**(로그 waiting 최대 132), 운영 7일 대기 최대 120 | 500·응답 없음 → 빠른 503 | 풀 크기를 늘리기보다 대기 상한 — DB(Supabase) 연결 한도도 있음 |
| 2 | Tomcat 최대 스레드 200 → 예: 40 + 대기열 상한 | 복제 스레드 73→217개, NMT 스레드 8→30MiB. 운영 7일 최대 256 | 스레드 스택·스레드별 버퍼 약 20MiB↓ | 줄이면 몰릴 때 대기 — 3단계 거절과 같이 |
| 2 | HttpClient 하나로 묶기 | 선택기 스레드 9개(`HttpClient-N-SelectorManager`) | 스레드 약 8개↓ | |
| **3 (1순위)** | 사진 API: 동시 처리 제한 + 이미지를 힙에 통째로 올리지 않기(받는 즉시 줄여 읽거나 크기 제한을 낮춤) + 넘치면 사진 없이/503 + `Retry-After` | 첫 실행 힙 OOM(Humongous 68MiB/힙 144MiB). 세 번째 실행 10 VU OOMKilled 2회·멈춤 1회(사진 요청 7개가 붙잡힌 채 645→781MiB, 0.125 CPU). 요청당 이미지 최대 12장 × 최대 4MiB | 프로세스 종료를 없앰(가장 큰 위험) | 사진이 늦게 뜨거나 빠질 수 있음 — 앱은 빈 목록이면 사진 칸을 숨긴다 |
| **3 (2순위)** | 영상 분석 파이썬: 메모리 여유를 보고 시작(동시 1개), 아니면 대기열에 남김 | 세 번째 실행 OOM은 분석 시작 직후. 파이썬 1개 81~133MiB, 운영 java 526 + 파이썬 = 607~659MiB(서비스 몫 659, 추정) | 최대 약 130MiB 몰림 제거 | 분석 대기 늘어남(이미 Kafka에 있어 잃지는 않음) |
| 3 | 전체 동시 처리 상한(필터 세마포어) → 넘치면 503 + `Retry-After` | 모든 회차 429/503 0건, 100 VU부터 응답 없음 | 응답 없음 → 정상 거절 | 상한값은 2단계 뒤 다시 잰다 |

## D. 사람이 몰려도 5xx 대신 정상 거절(429/503 + `Retry-After`)로 가려면 막을 곳

| # | 곳 | 지금 동작 | 바꿀 방향 |
|---|---|---|---|
| 1 | DB 연결 대기 — `src/main/resources/application.yml:21`(Hikari 기본값: 풀 10, 대기 30초), 처리기 없음 | 30초 기다린 뒤 `SQLTransientConnectionException` → **500**. 복제 150 VU 500 39건이 전부 이것(B-3). 운영 7일 대기 최대 120 | 대기 시간을 짧게 + `CannotGetJdbcConnectionException`을 503 + `Retry-After`로(`TaskRejectionHandler.java:18` 옆) |
| 2 | Tomcat 요청 줄 — `application.yml:8`(최대 스레드·accept-count 기본값) | 200개가 바쁘면 연결이 쌓여 클라이언트 시간 초과(**응답 없음**) | 동시 처리 상한을 두고 넘치면 즉시 503(필터에서 세마포어) |
| 3 | 사진 — `PlacePhotoController.java:53` → `KakaoPhotoSelector.java:94`(이미지 받기 최대 12번), `ImageDownscaler.java:34`, `KakaoPhotoSelector.java:122`(Gemini) | 요청 스레드에서 동시 개수 제한 없이 이미지를 통째로 힙에 받음 → 첫 복제 실행에서 **힙 OOM으로 java 종료 1회**, Humongous 증가 뒤 컨테이너 OOM 1회(복제 조건), 세 번째 실행에서는 분석 파이썬과 겹쳐 컨테이너 OOM | 동시 N개 넘으면 사진 없이(빈 목록) 또는 503 + `Retry-After`, 이미지는 스트림으로 줄여 읽기 — **가장 먼저** |
| 4 | 영상 분석 — `application.yml:132`(Kafka 동시 2), `PipelineRunner.java:123`(다운로드만 1개 제한) | 파이썬 2개가 힙 밖 메모리 약 260MiB까지 | 메모리 여유를 보고 시작, 아니면 대기열에 남김(이미 Kafka에 있음) |
| 5 | 작업 거절 — `TaskRejectionHandler.java:20` | 503, **`Retry-After` 없음** | 헤더 추가 |
| 6 | 하루 한도 — `QuotaExceededHandler.java:17` | 429, **`Retry-After` 없음** | 한국 자정까지 초 |
| 7 | 목록 대기 — `UserListReads.java:65`, `:68`, `:80` | 503, `Retry-After` 없음 | 헤더 추가 |
| 8 | SSE·대화 슬롯 — `TripStreams.java:73`, `:79`, `:84`, `EventTickets.java:25`, `ConversationStreams.java:54` | 429, `Retry-After` 없음 | 헤더 추가(운영 7일 SSE 429 27건) |
| 9 | 로그인 교환·관리자 — `AuthController.java:56`, `:68`, `AdminGuard.java:47` | 429, `Retry-After` 없음 | 헤더 추가(낮은 우선) |
| 참고 | `IpRateLimitFilter.java:51`, `TripShareLinkController.java:128`, `TripMemberController.java:37`, `TripDraftController.java:127` | 이미 `Retry-After` 있음 | 이 방식에 맞춘다 |

## 재현 방법

```bash
bash docs/memory-diet/00-baseline/reproduce/run_all.sh   # 측정 약 42분(세 번째 실행 17:05~17:47), 상한 LIMIT_MIN=150
```

- 순서: JAR·이미지 빌드 → 보정 2회(상한 1200MiB, glibc 기본 / `MALLOC_ARENA_MAX=2`) → 상한 계산([calib_limit.py](reproduce/calib_limit.py)) → 본 측정 2회·큰 사진 1회 → (본 측정이 첫 단계도 못 버티면) 조회·메모만 대체 회차 → 표·SVG 차트 → Chrome으로 PNG(제한 시간 있음) → 내림.
- 차트는 표준 라이브러리로 그린 SVG(`img/*.svg`)가 원본이다. PNG는 Chrome 변환 결과다.
- 운영 읽기: `ssh … 'free -m; swapon --show; vmstat 1 5; ps …; cat /proc/<pid>/status; jcmd <pid> GC.heap_info; jcmd <pid> VM.flags; jcmd <pid> Compiler.codecache'`(쓰기·멈춤 명령 없음, NMT 안 켬).
- Grafana 7일: [prod_grafana_7d.py](reproduce/prod_grafana_7d.py)(키는 `~/.trova-grafana.env`에서 읽고 출력하지 않음).
- 표·차트: [report_memdiet.py](reproduce/report_memdiet.py)(저장된 원본만 읽음).

## 캡처

| 파일 | 내용 |
|---|---|
| [img/prod-grafana-7d.svg](img/prod-grafana-7d.svg) | 운영 7일 8개 패널(힙·메모리·GC·p95·5xx/429·스레드·DB·헬스 체크·steal) |
| [img/replica-nmt.svg](img/replica-nmt.svg) | 복제 JVM 영역별 메모리 + NMT 밖(아레나) — 기본값 대 `MALLOC_ARENA_MAX=2` |
| [img/replica-memory-timeline.svg](img/replica-memory-timeline.svg) | 회차별 컨테이너 메모리 5초 추이(기동→예열→단계, OOM 순간 포함) |
| [img/replica-stages.svg](img/replica-stages.svg) · [png](img/replica-stages.png) | 단계별 p95·오류 비율·메모리 |
| [img/local-admin-server.png](img/local-admin-server.png) | 로컬 관리자 대시보드 서버·AI 화면(2026-12-02 15:34) |

## 못 한 것과 이유

- **PNG 3장**(prod-grafana-7d, replica-nmt, replica-memory-timeline): 헤드리스 Chrome이 SVG 변환에서 끝나지 않고 멈춰 매니저가 중단했다. SVG는 있고, PDF 단계에서 변환한다. `run_all.sh`에 제한 시간을 두었다.
- **섞인 부하의 단계별 한계**: 섞인 부하는 세 번째 실행에서 10 VU를 못 넘겨서(2회 종료·1회 멈춤) 25 VU 이상의 p95·오류는 조회·메모만 회차로만 있다. 3단계(무거운 일 동시 제한) 뒤 같은 도구로 다시 잰다.
- **main-1의 단계 기록**: 10 VU 중 `jcmd`가 60초 응답 없음(컨테이너 770MiB)으로 도구가 멈춰 stages.json이 없다. docker stats·k6 원본은 있다.
- **같은 조건 2회 반복**: 본 측정(main) 2회는 모두 10 VU에서 끝났다. 조회·메모만 회차는 1회다(추가 측정 없이 마무리하기로 함).
- **운영 NMT·THP 설정**: 운영에서는 NMT를 켜지 않았다(지시). THP 설정 파일도 읽지 않았다. 운영 NMT 밖 몫(약 25~50MiB)은 추정이다. 1단계 전후 비교 때 `/sys/kernel/mm/transparent_hugepage/enabled`를 읽기만 해서 확인한다.
- **복제와 운영의 차이**: arm64·JDK 21.0.13(운영 x86·21.0.12), DB·Kafka 로컬, 0.125 CPU. 지연 숫자는 운영과 바로 비교하지 않는다.
- **DB 대기 120(운영 11-27)의 원인 작업**: 기록이 없어 찾지 못했다.

# 서버 메모리 아끼기 10단계 — 메모리 개선 전/후, 같은 조건에서 버티는 동시 사용자 수 (T88)

> **상태(2026-12-14): 아직 재지 않았다 — 하네스와 고정 시나리오만 있다.** 막힌 이유 두 가지:
> 1. 작업자 명령 가드가 새 `reproduce/run_all.sh` 실행을 막았다("추적·변경 여부를 확인하지 못한 셸 스크립트", main에 없는 스크립트). 우회하지 않았다.
> 2. 호스트가 측정 조건이 아니었다: 에뮬레이터 프로세스 4개(qemu 작업 집합 약 7.4GB), 다른 컨테이너 `t64-qa-db`, 다른 세션의 로컬 서버와 Gradle 데몬 1개, 남은 메모리 5.6GB(11:56 preflight). 사용자 작업일 수 있어 끄지 않았다.
>
> 두 JAR가 같은 하네스로 뜨는지 확인(`check`)도 하지 못했다. 아래 시나리오·기준은 측정 전 고정값으로 그대로 둔다.
>
> **운영 숫자가 아니다.** 맥 Docker Desktop에서 전·후를 모두 잰다(2026-12-14 사용자 결정, 윈도우 호스트 사용 중). **다른 단계 숫자(맥 0~4단계, 윈도우 5·6단계)와 직접 비교하지 않는다**(호스트·시점·도커 구현이 다르다).

## 묻는 것

"메모리 개선 전 구조와 지금 구조가 같은 조건에서 동시 사용자 몇 명까지 버티나" 한 가지. 답은 "전 X명 / 후 Y명(기준 충족 최대)".
이력서에 쓸 숫자라서 **나온 숫자 그대로** 쓴다. 아래 시나리오·기준·단계·조건은 **측정 전에 고정**했고(이 README의 첫 커밋), 결과를 보고 바꾸지 않는다.

## 비교 대상

| | 커밋 | 무엇 | JVM 설정 |
|---|---|---|---|
| 전 | `3563c703`(2026-12-01) | 사진 API 출시 직후, 메모리 개선 0단계 전. 사진 새 검색 제한·API 동시 처리 상한·남은 메모리 기준 제한·분석 재사용 없음 | 그때 운영: G1, `-Xmx144m`(1단계 c1 = `01-jvm-flags/reproduce/configs/c1-base.env`) |
| 후 | `ffcd1fa5`(2026-12-13 배포, 지금 운영 main) | 사진 새 검색 제한(3단계)·분석 재사용(5단계)·API 동시 처리 상한(6단계)·남은 메모리 기준 사진 제한(`07-memory-aware-limits`, T83) + 외부 호출 연결 재사용(T85)·분석 CPU 줄이기(T87) | 지금 운영: c5(`03-heavy-limits/reproduce/configs/c5-c1only.env` — SerialGC·코드 캐시·메타 상한·C1만·아레나 2), `-Xmx144m` |

- 두 커밋 소스를 `git archive`로 꺼내 각각 JAR를 빌드한다(5·6단계와 같은 방식, sha256 앞 16자는 `raw/<측정>/jars.txt`).
- 앱 환경 값은 두 쪽 모두 운영 기본값(후의 제한 기능은 모두 켜짐). 복제 하네스가 공통으로 덮는 값만 같게 덮는다: 사용자·공유·사진 한도 크게(부하가 한 사용자 한도에 걸리지 않게), IP 한도 끔(부하가 k6 한 곳에서 옴), 자동 초안 끔, Kafka 대기열(3단계 compose 그대로).
- 측정 전에 두 JAR를 같은 seed·하네스로 한 번씩 짧게 띄워 확인한다(`run_all.sh check`, 원본 `raw/check/`).

## 시나리오(측정 전에 고정)

- **섞인 사용자 흐름**: 조회(홈·여행 상세·장소 목록) + 장소 사진 열기(새 검색 포함) + 영상 공유 분석을 동시에.
  - 사용자 흐름: 1단계 `01-jvm-flags/reproduce/flow.js` 그대로의 비율(앱 열기 홈 8개 → 85% 여행 상세 5개 → 장소 1~3곳 상세+사진 → 30% 메모·10% 순서 → 20% 다른 날 빈 시간 추천 → 15% 대안, 생각 3~15초·세션 사이 5~20초, SSE 사용자의 60%). 사진은 앱처럼 10초 시간 초과, 나머지 30초.
  - **영상 분석은 단계마다 사용자 10명당 1개를 같은 순간에(최대 5개)**: 10명 1개, 20명 2개, 30명 3개, 50·75·100명 5개. 4단계 `burst.js` share(서로 다른 영상, 인스타 릴스·유튜브 쇼츠 번갈아)로 단계 시작 1초 뒤에 보낸다. 사용자 201~205.
  - 그래서 흐름 안의 5% 영상 공유는 끈다(`flow.js` 복사본의 `SHARE_RATIO=0`, 이 폴더 `reproduce/flow.js`). 분석 수가 단계마다 정해지게 하려고 바꾼 유일한 점이다.
- **단계**: 사용자 10 → 20 → 30 → 50 → 75 → 100명, 단계당 흐름 3분(180초, 들어오기는 처음 30초에 흩어서), 단계 사이 쉼 20초.
  - 흐름이 끝나면 그 단계 분석 작업이 모두 끝날 때까지 최대 5분 기다린다(단계 안). 쉼 20초는 그 뒤.
- **버틴다 기준(고정)** — 그 단계에서 아래를 모두 만족하면 통과. **첫 실패 단계에서 그 회차를 멈춘다.**
  1. 앱 종료·OOM 0(컨테이너 실행 중, `OOMKilled` 아님, cgroup `oom_kill` 증가 0).
  2. 5xx 0 — 흐름·SSE·공유 요청의 500~599 중 **503을 뺀 것**.
  3. 응답 없음 1% 미만 — 흐름·공유 요청 중 k6 시간 초과(응답 없이 끊김). 시간 초과는 시리즈 규칙대로 30초(사진만 앱과 같은 10초, [1단계](../01-jvm-flags/README.md)와 같은 정의). SSE는 일부러 오래 여는 연결이라 분모·분자에서 뺀다.
  4. 분석 작업 실패 0 — 그 단계 작업 중 `FAILED`, 또는 5분 대기 안에 끝나지 않은 작업.
  - 503(`Retry-After`, 정상 거절)은 실패로 치지 않는다. 단계별 수·비율과 사유(입장 상한·사진 제한)를 따로 적는다.
- **결과 지표**: 기준을 충족한 최대 사용자 수, 단계별 성공 요청 수·503 수·응답 없음·p95, 컨테이너 최대 메모리·cgroup 남은 메모리 최저(상한 764MiB − 최대), GC 최대 멈춤·Full GC 수(gc.log, 단계 시간 안), 앱 종료/OOM 여부.

## 조건

- **실행 기기: 맥 Docker Desktop**(사용자 결정 2026-12-14, 윈도우 호스트 사용 중). 이 단계의 전·후는 같은 맥에서 재고, 윈도우에서 잰 5·6단계 숫자와 직접 비교하지 않는다. 하네스(`run_all.sh`)는 윈도우 Git Bash에서도 그대로 돈다(호스트 지표만 OS별로 읽음).
- 4~6단계와 같은 복제 조건: 앱 0.125 CPU(기동·예열만 1 CPU), `ActiveProcessorCount=2`, 컨테이너 상한 764MiB, java에만 THP 끔, Kafka 대기열, DB 연결 10, 가짜 외부 API(`00-baseline/reproduce/fake_external.py`), 가짜 분석 파이썬(`fake_pipeline.py`, 110MiB·25초), 자동 초안 끔.
- 회차마다: 깨끗이 띄움(DB·Kafka 새로) → 1 CPU 기동 → seed(3단계 `seed.sql` + 4단계 `seed_burst.sql`) → 예열 150초(5명)·사진 예열 90초(3명) → 0.125 CPU → 60초 쉼 → 단계들.
- 순서 ABBA(1 전 · 2 후 · 3 후 · 4 전).
- 시작 전·회차마다 에뮬레이터 프로세스 0개, 다른 컨테이너 없음, Gradle 데몬 수, 호스트 사용 가능 메모리를 `raw/<측정>/host.jsonl`에 남긴다. 에뮬레이터나 다른 컨테이너가 있으면 하네스가 끄지 않고 멈춘다.
- 호스트 지표 정의(OS별, `run_all.sh`·`run_capacity.py`):

  | 지표 | 맥 | 윈도우 |
  |---|---|---|
  | 호스트 CPU %(10초 평균) | `top -l 6 -s 2 -n 0`의 `CPU usage` user+sys, 첫 표본(누적값)을 뺀 5개 평균 | `typeperf \Processor(_Total)\% Processor Time` 2초 × 5 평균 |
  | 남은 메모리 MB | `vm_stat`의 free+inactive+speculative 페이지 × 페이지 크기 | `typeperf \Memory\Available MBytes` |
  | 에뮬레이터 프로세스 | `pgrep -f 'qemu-system\|emulator'` 개수 | `tasklist`의 `qemu-system-x86_64.exe`·`emulator.exe` |
  | 포트 19196·19197 | `lsof -nP -iTCP:19196 -iTCP:19197 -sTCP:LISTEN` | `netstat -ano` |
  | 메모리 상위 프로세스 | `ps -A -o rss=,comm=` 실행 파일 이름(basename)별 RSS 합 | `tasklist` 작업 집합 합 |

  다른 컨테이너(`docker ps`)·Gradle 데몬(`jps`)은 두 OS 같다.
- **Gemini·카카오·Google 실제 호출 0회.** 앱·가짜 서버는 바깥으로 나가지 못하는 내부 네트워크에만 있고, 키는 모두 가짜 값(`fake-isolated-t56`)이다.

## 결과

(측정 뒤 채움)

## 다시 재기

```bash
bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh preflight
bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh check 3563c703 ffcd1fa5
bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh measure 3563c703 ffcd1fa5 replica
bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh report replica
bash docs/memory-diet/10-capacity-before-after/reproduce/run_all.sh down
```

| 파일 | 무엇 |
|---|---|
| `reproduce/run_all.sh` | 6단계 것을 옮김. JAR 2개 빌드·이미지·인증서·토큰 → 회차 ABBA → 요약 |
| `reproduce/run_capacity.py` | 한 회차: 기동·예열(4단계 도구) → 단계 10~100명, 단계마다 판정 |
| `reproduce/report_capacity.py` | `raw/<측정>/summary.md`·`summary.json` |
| `reproduce/flow.js` | 1단계 `flow.js` 복사본 + `SHARE_RATIO` |
| `reproduce/compose.override.yml` | 3단계 compose 위에 프로젝트 t88·마운트만 덮음 |

# 7단계 — 남은 메모리 기준 제한 (T83)

상태: **준비만 끝남(2026-12-11, 맥)**. 본 실험(한계 측정 → 설계 → ABBA 전/후)은 아직 하지 않았다.
본 실험은 윈도우 Docker Desktop(WSL2)에서 한국 시간 01~07시에 실제 Gemini·카카오로 한다(승인 범위: Gemini 실험 전체 최대 120회, 카카오 사용, Google Places 0회).

> 시리즈 표(../README.md)의 "7 예정(OS 정리)" 줄은 이 단계와 번호가 겹친다. 본 실험 결과를 넣을 때 시리즈 표에서 번호를 정리한다(정할 것 6).

> 2026-12-12 갱신: 한계 측정(맥 Docker)이 끝났고, 그 결과로 사진 새 검색 제한을 남은 메모리 기준으로 바꿨다(아래 두 절, 자세한 설계는 [design.md](design.md)).
>
> 2026-12-12 오후 갱신: ABBA 1차(맥)는 **개선 0**이었고 원인은 변경 자체가 아니라 실험 조건이었다 — 사진 2곳 = 기본 자리 2개라 더 준 자리가 한 번도 안 쓰였고, 분석 차이는 날씨 스케줄러·접수 시간 초과 때문이었다. 또 거절은 한계 측정까지 포함해 전부 `wait_timeout`(`busy` 0)이라 설계 1절의 전제가 원자료와 맞지 않는다. 아래 "ABBA 1차 결과와 원인" 절, 원자료 `raw/abba-mac/`·`raw/limit-mac/`(이 커밋에 함께 넣음).
>
> 2026-12-12 저녁 갱신: ABBA 2차(맥, 사진 4곳 동시)에서 더 준 자리가 after 두 회차 모두 쓰였고(`allow` 2), 사진 준비 중앙값이 평균 55.3 → 44.4초(−20%)로 미리 정한 기준을 넘어 **유지(운영 반영 후보)**로 판정했다. 아래 "ABBA 2차 결과와 판정" 절, 원자료 `raw/abba2-mac/`.

## 한계 측정 (2026-12-12, 맥 Docker)

맥 Docker, 운영 JVM 옵션·CPU 0.125·메모리 상한·실제 Gemini/카카오. 원자료 `raw/limit-mac/summary.md`(매니저가 맥에서 만듦, ABBA 1차 분석 커밋에서 함께 넣음). 아래는 요약.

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
  - **바로잡음(ABBA 1차 분석 때)**: `results.json`의 `trova.heavy.rejected{reason}`를 다시 보니 6단계 모두 `wait_timeout`만 있고(2·3·4·3·4·4건) `busy`는 0이다. 고정 자리가 막은 것이 아니라 **자리를 받은 검색이 2초 안에 안 끝난 것**이 전부였다. 아래 "ABBA 1차 결과와 원인".

## 설계 (2026-12-12)

사진 새 검색(`photoWorkLimiter`)만 바꾼다. 자세한 근거·버린 방법은 [design.md](design.md).

- 기본 자리 2개는 지금처럼 늘 준다. 그 위 **하드 상한 4**까지는 남은 메모리 **≥ 200MiB**이고 PSI memory some avg10 **≤ 1%**, PSI cpu some avg10 **≤ 50%**(잠정)일 때만 더 준다. 아니면 지금처럼 50ms 기다린 뒤 503 + Retry-After.
- 남은 메모리: cgroup `memory.max − memory.current + inactive_file`(측정의 "남은 메모리"와 같은 정의), 상한이 없으면 `/proc/meminfo` MemAvailable(운영 VM, `HostProcMetrics`와 같은 값). 값을 못 읽으면 기본 2개만 — 지금과 같다.
- 안전선 200 = 분석 파이썬 1개(약 110MiB) + 더 준 사진 2건(각 최대 30MiB 추정) + 여유 30. 측정 최저 229MiB라 측정 범위에서는 메모리 조건이 열리고, 분석이 더 겹쳐 남은 메모리가 줄면 2개로 돌아간다.
- CPU 조건을 넣은 이유: 측정에서 먼저 한계에 닿은 것이 CPU — 포화일 때 사진을 더 받으면 분석·조회만 느려진다. 값 50%는 원자료의 CPU PSI(u50 정상 vs u100 포화)를 보고 ABBA 전에 맞춘다.
- 버린 방법: 고정 개수만 늘리기(메모리가 줄 때 되돌릴 장치 없음 — 스왑 0이라 넘치면 서버 종료), CPU 기준만(죽는 위험은 메모리), 대기열(범위 밖, 요청 스레드만 붙잡음).
- 켜기·끄기: `APP_HEAVY_PHOTO_MEMORY_AWARE`(기본 `true`, `false`면 T83 전과 같음), `APP_HEAVY_PHOTO_HARD_MAX`(4), `APP_HEAVY_PHOTO_MIN_FREE_MIB`(200), `APP_HEAVY_PHOTO_MAX_MEMORY_PRESSURE`(1.0), `APP_HEAVY_PHOTO_MAX_CPU_PRESSURE`(50.0). 기본 `true`는 이 실험 브랜치에서만이고, 운영 반영은 ABBA 뒤 별도 승인.
- 볼 지표: `trova.heavy.extra{outcome}`(allow·low_memory·memory_pressure·cpu_pressure·unreadable·hard_max), `trova.heavy.max.hard`, 기존 `trova.heavy.rejected{reason}`(`busy`가 줄어야 한다. `wait_timeout`은 이 변경과 무관).

## ABBA 1차 결과와 원인 (2026-12-12, 맥 Docker)

원자료 `raw/abba-mac/`(summary.md·results.json·app-r*.log·gate.jsonl·cgroup.jsonl 등). 관문의 요청별 기록(`state/requests.jsonl`, 커밋하지 않음 —
쿼리·헤더 없이 시각·경로·호출 주체·시간만)은 숫자만 아래에 옮겼다. 사용자 50·분석 2·사진 2, CPU 0.125, 회차마다 JVM·DB 새로.

| 회차 | 분석 완료 | 사진 성공/503 | 사진 거절 이유 | heavy active 최대 | CPU 제한% | PSI cpu some avg10 최대 | cgroup 남은 최저 | Gemini 보냄/거절 |
|---|---|---|---|---|---|---|---|---|
| r1-before | 0/2 | 1/3 | wait_timeout 3 | 2 | 180 | 96 | 258MiB | 14/36 |
| r2-after | 2/2 | 0/4 | wait_timeout 4 | 2 | 161 | 96 | 283MiB | 6/0 |
| r3-after | 2/2 | 0/4 | wait_timeout 4 | 2 | 168 | 97 | 270MiB | 5/0 |
| r4-before | 1/2 (서버는 2/2) | 0/4 | wait_timeout 4 | 2 | 171 | 97 | 277MiB | 5/0 |

### 원인 1 — 사진: 변경이 한 번도 쓰이지 않았고, 검색 자체가 20~80초 걸린다

- **`wait_timeout`의 뜻**(코드 `PlacePhotoService.awaitSearch`): 자리(`HeavyWorkLimiter`)는 **받았고** 검색은 실행기(`photoSearchExecutor`)에서 도는데,
  요청이 `request-wait-ms`(2초) 안에 결과를 못 받아 503 + `Retry-After` 8초로 끝난 것. 검색은 계속 돌아 저장된다. `busy`(자리 없음)와 다르다.
- **2초의 출처**(ADR 0066 보강 #603, `application.yml` 주석): 검색이 끝나기를 기다리는 값이 아니라 "요청을 앱 시간 초과 10초까지 붙잡지 않는" 값이다.
  0.125 CPU에서 혼자 연 장소도 새 검색이 약 5초였고, 5초로 기다리게 했을 때 503 응답도 p95 7~9초(CPU 앞 줄)여서 2초로 줄였다.
  즉 설계상 붐빌 때 첫 조회는 503, 앱은 `Retry-After` 뒤 다시 물어 저장된 결과를 받는다.
- **더 준 자리가 안 쓰인 까닭**: 사진이 단계당 2곳 = 기본 자리 2개라 기본 자리가 찬 적이 없다(`busy` 0, `heavy active` 최대 2, `trova.heavy.extra` 판단 0회).
  한계 측정 6단계도 거절은 전부 `wait_timeout`(2·3·4·3·4·4건)이고 `busy` 0이다. 설계 1절의 "기본 자리가 막혀 busy"는 원자료와 맞지 않았다.
  더구나 부하 중 PSI cpu some avg10이 90~97%라, 사진이 더 와도 CPU 조건(≤ 50)에서 `cpu_pressure`로 막혔을 것이다.
- **검색 시간 나누기**: t=0은 첫 503 시각 − 2초(요청 도착), 카카오·Gemini 시각은 관문 요청 기록(시작 시각·걸린 시간). 이미지 받기·줄이기는
  관문을 거치지 않아(앱이 이미지 호스트에 직접) "이미지 검색 → Gemini 시작" 사이로만 보인다. 회차마다 Gemini는 한 곳만 불렸다(다른 곳은 Gemini 전에 끝남).

  | 측정 | 이름 보정(카카오) 시작 | 이미지 검색 | 받기·줄이기(검색→Gemini) | Gemini(재시도 포함) | 검색 끝 |
  |---|---|---|---|---|---|
  | ABBA r1 | +6.9초 | +8.0 | 68.7초 | 3.0초 | ≈ +80 |
  | ABBA r2 | +18.8 | +21.5 | 50.5 | 3.0 | ≈ +75 |
  | ABBA r3 | +19.4 | +21.4 | 58.4 | 2.0 | ≈ +82 |
  | ABBA r4 | +16.8 | +20.2 | 53.4 | 2.2 | ≈ +76 |
  | 한계 u10(첫 단계, 갓 띄운 JVM) | +4.3 | +7.3 | 35.2 | 6.3(503) + 3.3 | ≈ +55 |
  | 한계 u25 | +1.7 | +2.2 | 31.4 | 12.6(503) + 4.2(503) + 4.1 | ≈ +64 |
  | 한계 u50-a2 | +1.6 | +1.8 | 25.0 / 28.2 | 5.5 / 4.4 | ≈ +32 / +34 |
  | 한계 u50-a3 | +1.3 | +1.6 | 6.0 | 2.2(503) + 8.1 | ≈ +20 |
  | 한계 u100-a3 | +2.1 | +2.3 | 12.8 / 33.6 | 4.4 / 13.6 | ≈ +20 / +50 |

  - 가장 큰 몫은 **이미지 받기·줄이기**(최대 12장을 차례로 받고 원본을 디코딩해 줄임): 6~35초(한계, JVM이 이미 돈 상태), 50~69초(ABBA, 회차마다 갓 띄운 JVM).
    카카오 호출 자체는 0.1초 안팎. 같은 단계에서 네트워크 조건은 같으니, 회차·단계별 차이는 CPU(제한 161~180%, PSI 90%대)와 첫 실행 코드(JIT 전)로 보인다 —
    다만 받기(네트워크)와 줄이기(CPU)를 지금 원자료로는 나눌 수 없다.
  - ABBA에서 이름 보정 전 7~19초: 한도 확인(DB)·실행기 대기가 갓 띄운 JVM + 사용자 50명 시작과 겹친 시간(한계 측정은 1~4초).
  - Gemini 한 번 2~14초, 과부하 503이 나면 재시도까지 합쳐 최대 약 30초(u25).
  - 앱 쪽 요청은 첫 요청(2초에 503) + 8초 뒤 한 번 더(다시 2초에 503)라 약 12초 안에 검색이 끝나야 "성공"인데, 검색은 20~82초 → 0/4가 당연하다.
    가끔 나온 "성공"(r1·u25·u50-a3 각 1)은 Gemini 호출이 없던 쪽 장소(Gemini 전에 결과 없음·일시 실패로 끝남)로 보인다 — 사진을 보여 준 성공이 아닐 수 있다.
- **운영에서도 생기나**: 운영 JVM은 오래 떠 있어 첫 실행 비용이 없고 이미지 호스트까지 네트워크도 다르다. 하지만 CPU 몫(0.125 상당)과 Gemini(같은 API, 2~14초·
  과부하 503)는 같다. 그래서 분석이 도는 동안의 새 검색은 한계 측정 쪽(약 20~60초)에 가까울 것이고, 첫 조회와 8초 뒤 조회는 운영에서도 503일 가능성이 크다.
  사진이 실제로 보이는지는 앱이 `Retry-After`를 몇 번 따라가느냐(ADR 0066 앱 작업)에 달렸다. 운영 숫자는 아래 시간 나누기 로그가 들어가야 잴 수 있다.

### 원인 2 — 분석 완료 차이(before 1/4 vs after 4/4)는 실험 조건 때문이다

- **r1 0/2 = 날씨 스케줄러가 Gemini 단계 몫을 먼저 씀**. `WeatherCheckScheduler`는 한국 8·12·16·20시에 오늘~5일 뒤 일차를 보는데, 시드의 일차 날짜가
  2026-12-10~12(고정)라 실험 날 12-12 일차 100개가 걸렸다. r1은 11:58에 시작해 12:00:03~12:06:14에 일차마다 장소 태깅(`PlaceTaggingRunner`, Gemini)이 돌았다.
  관문 기록: 단계 시작 전(몫 0) 53건 거절, 단계 시작 뒤 파이썬 Gemini 13건(12:01:02~12:03:24 — 분석 두 건의 첫 Gemini보다 앞)이 단계 몫 14 중 13을 먹었고,
  분석의 Gemini는 12:03:59·12:06:11에 `403 stage-allowance`로 거절돼 둘 다 FAILED(`results.json` error). 단계 거절 36건은 대부분 태깅이다.
- **r4 1/2 = 실행기가 접수 응답을 30초 안에 못 받아 jobId를 잃음**. 첫 접수(POST /api/shares)가 `status 0, jobId null`(30초 초과)였는데, 앱 로그에는
  그 작업(ProcessingJob 1)이 12:29:19에 DONE(실행 146초)으로 남아 있다 — 서버에서는 2/2. 회차 첫 접수 시간: r1 18.7초, r2 21.9초, r3 28.8초, r4 30초 초과
  (같은 회차 두 번째 접수는 2.4~4.3초, 한계 측정 첫 단계는 4.6초). 갓 띄운 JVM에 사용자 50명이 같이 시작하는 ABBA에서만 첫 접수가 느렸다.
- **바로잡으면**: r1은 무효, r2·r3·r4 모두 2/2. 분석 끝 시간도 r2 145·257초, r3 175·259초, r4 244초(두 번째)로 비슷하다(두 번째 분석은 내려받기 차례를
  135~146초 기다림 — 다운로드 동시 1). **분석 쪽 차이는 없다** — 이 변경은 사진 자리만 바꾸므로 예상과 같다. "after 4/4"를 개선으로 읽으면 안 된다.

### 해결책 비교

| 안 | 숫자 근거 | 판단 |
|---|---|---|
| 사진을 비동기로("준비 중" 뒤 채우기) | 서버는 이미 503 + `Retry-After` + 뒤에서 끝까지 찾아 저장(ADR 0066). 남은 차이는 앱이 다시 묻는 횟수 — 사용자 화면 동작이 바뀜 | **보류**(앱·사용자 결정). 아래 2차에서 "준비 시간"을 재면 필요한 재시도 횟수가 나온다 |
| 2초 기다림을 늘리기 | 검색이 20~82초라 맞추려면 앱 시간 초과 10초를 넘는다. #603에서 5초도 503 p95 7~9초 | **버림** |
| 분석 파이썬 낮은 CPU 우선순위(nice) | ADR 0039: 운영 측정에서 조회가 나아지지 않고 릴스만 시간 초과. 이번 원자료로는 사진 지연 중 CPU 몫을 아직 못 나눔 | **버림**(ADR과 부딪힘, 근거 부족) |
| 남은 메모리 기준 되돌리기 | 10단계 모두 `busy` 0 — 이 변경이 겨냥한 상황이 측정에서 한 번도 없었다. 부하 중 PSI cpu 90~97%라 열릴 조건도 드묾 | **2차 결과로 결정**(아래 판정 기준). 사진 3곳 이상 동시는 아직 안 쟀다 |
| **측정 바로잡기 + 사진 새 검색 시간 나누기 로그** | 위 세 실험 조건(사진 수, 스케줄러, 접수 시간 초과)과 "성공" 지표가 결과를 정했다. 받기·줄이기를 못 나눠 다음 수(받기 병렬·썸네일·장수 줄이기)를 고를 근거가 없다 | **고름**(화면 동작·ADR 변화 없음) |

고른 것(이 커밋):
- 앱: `PhotoSearchTimings` — 사진 새 검색 한 번의 실행기 대기·한도 확인·이름 보정·이미지 검색·이미지 받기(장 수)·줄이기·Gemini·저장 시간을 한 줄로 남긴다.
  `장소 사진 새 검색 시간(placeId=…, 사진 n장, traceId=…): 실행기 대기 …ms · … · 합계 …ms`(뒤에서 찾기는 "뒤에서 찾기 시간"). 동작은 바꾸지 않는다.
  테스트 `PhotoSearchTimingsTest`(4)·`KakaoPhotoSelectorTimingTest`(2) — 클래스가 없을 때 컴파일 실패 확인, 받기 시간 재기 빼기·합 대신 덮어쓰기 두 변형이 4개 실패로 잡히고 되돌림.
  사진 패키지 테스트 전체(기존 `PlacePhotoServiceTest` 47개 포함) 통과. 전체 `./gradlew test`는 매니저가 돌린다.
- 실험(`reproduce/`):
  - `seed_t83.sql`: 여행·일차 날짜를 오늘 60일 전으로 — 날씨 스케줄러가 시드 일차를 보지 않는다.
  - `run_t83.py`: 접수 기다림 30 → 120초(`SHARE_POST_TIMEOUT_S`), 그래도 못 받으면 그 사용자의 작업 id를 DB에서 찾음(`jobIdFromDb`).
    Prometheus `trova_heavy_extra_total{outcome}` 수집, 요약 표에 "사진 첫 응답 성공·준비/못 받음·준비 중앙·최대 초", "사진 거절 이유", "더 준 자리 판단", "PSI cpu" 열.
    계획의 `app_env_by_jar`로 같은 JAR의 전/후를 환경 값 하나로 나눔(compose에 `APP_HEAVY_PHOTO_MEMORY_AWARE` 전달, 기본 true).
  - `t83.js`: 사진은 `Retry-After`를 따라 처음 2xx까지 다시 묻고(상한 `PHOTO_READY_CAP_S`, 기본 120초) 준비 시간(`lat_photo_ready`)을 잰다. 첫 응답 성공(`n_photo_first_ok`)은 1차의 "사진 성공"과 같은 뜻으로 남긴다.
  - `plans/abba2.json`, `run_all.sh abba2`, `test_t83_safety.py`에 2차 몫·조건 검사(파이썬 테스트는 매니저가 돌린다 — 작업자는 파이썬 실행 금지).

### 다음 실험 계획 — ABBA 2차 (Gemini 남은 몫 32회 안)

- 관문 누적 88/120 → 남은 32. 계획 `plans/abba2.json`: 단계 `u10-a0-p4`(조회 10명, 분석 0, **사진 4곳 동시** = 기본 2 + 더 줄 수 있는 2), 사진 시작 60초,
  준비 상한 150초, 단계 240~600초. 단계 몫 = 사진 4 × 2 = 8, 4회차(B A A B) = **32**. 실제 사용은 사진 한 곳당 Gemini 0~3회(과부하 503 재시도 포함, 한계 u25의 한 곳이 3회)라 회차당 4~8 예상.
  회차의 Gemini 거절이 0이 아니면 그 회차는 무효(거절된 검색은 빨리 "결과 없음"으로 끝나 준비 시간을 줄여 보이게 한다).
- 분석을 빼는 까닭: 이 변경은 사진 자리만 바꾸고, 1차 서버 쪽 분석은 전후 모두 2/2·시간 비슷. 분석 1개(몫 5)를 넣으면 사진 4곳을 못 넣는다.
- JAR: 이 커밋으로 하나만 만들어 전/후 둘 다 쓴다(시간 나누기 로그가 두 회차 모두 찍히게). before는 `APP_HEAVY_PHOTO_MEMORY_AWARE=false`, after는 `true`.

  ```bash
  bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh build-jar <이 커밋> t83-timing
  bash docs/memory-diet/07-memory-aware-limits/reproduce/run_all.sh abba2 \
    docs/memory-diet/07-memory-aware-limits/state/jars/t83-timing.jar docs/memory-diet/07-memory-aware-limits/state/jars/t83-timing.jar abba2-mac
  ```
- 판정 기준(미리 정함):
  - after에서 `더 준 자리 판단`에 `allow`가 있고, 사진 준비 중앙값이 두 before 회차의 차이보다 크게 짧으면 → 남은 메모리 기준 유지, 운영 반영 후보.
  - `allow`가 0(전부 `cpu_pressure` 등)이거나 준비 시간 차이가 before 두 회차 차이 안이면 → **되돌린다**(운영 반영 안 함, design.md에 근거 남김).
  - 어느 쪽이든 로그 `장소 사진 새 검색 시간`으로 받기·줄이기·Gemini 비중을 표로 남기고, 가장 큰 단계를 다음 개선 후보로 잡는다
    (받기가 크면 받기 병렬·장 수 줄이기, 줄이기가 크면 카카오 썸네일 우선, Gemini면 503 재시도 간격).

## ABBA 2차 결과와 판정 (2026-12-12 14:39~15:09, 맥 Docker)

원자료 `raw/abba2-mac/`(summary.md·results.json·app-r*.log·cgroup.jsonl·gate.jsonl 등). 매니저가 실행했다. JAR 하나(`t83-timing` = a5e10bcc, sha256 `50b5ed5f070f9c02…`)로
before는 `APP_HEAVY_PHOTO_MEMORY_AWARE=false`, after는 `true`. 단계 `u10-a0-p4`(조회 10명, 분석 0, 사진 4곳 동시), CPU 0.125, 회차마다 JVM·DB 새로.
한국 시간 창(01~07시) 밖이라 사용자 승인 예외로 돌렸고 사유가 summary.md에 남아 있다("사용자 승인 2026-12-12 낮: 이용자 적음, 지금 ABBA 진행(2차)").

| 회차 | 사진 준비 중앙·최대(초) | 사진 거절 이유 | 더 준 자리 판단 | heavy active 최대 | 컨테이너 최대 MiB | cgroup 남은 최저 MiB | PSI cpu some avg10 최대 | 조회 성공/503 · p95 ms | OOM | Gemini 보냄/거절 |
|---|---|---|---|---|---|---|---|---|---|---|
| r1-before | 57.6·61.5 | backfill_running 1, busy 3, wait_timeout 6 | 0 | 2 | 499.4 | 341.1 | 88.47 | 1096/0 · 554 | 0 | 3/0 |
| r2-after | 43.0·43.5 | wait_timeout 14 | allow 2 | 4 | 504.9 | 335.6 | 82.98 | 1159/0 · 431 | 0 | 3/0 |
| r3-after | 45.7·46.0 | wait_timeout 13 | allow 2 | 4 | 504.5 | 336.2 | 86.64 | 1113/0 · 499 | 0 | 3/0 |
| r4-before | 52.9·62.3 | busy 4, wait_timeout 8 | 0 | 2 | 498.4 | 342.2 | 86.81 | 1150/0 · 468 | 0 | 3/0 |

- 모든 회차 사진 4곳 모두 준비됨(첫 응답 성공 0, 준비 4/4, 못 받음 0), 조회 503·5xx 0, 멈춤·오류 없음. 더 준 자리 판단은 after 두 회차 모두 `allow` 2이고
  `cpu_pressure`·`low_memory`·`memory_pressure`·`unreadable`·`hard_max`는 0. 관문 누적 Gemini 88 → 100(회차당 3, 거절 0 — 회차 무효 조건에 걸리지 않음), 카카오 104 → 136.

### 판정 — 유지(운영 반영 후보)

미리 정한 기준(위 "다음 실험 계획" 판정 기준)대로 본다.
- after에 `allow`가 있다: r2·r3 모두 2. 1차와 달리 더 준 자리가 실제로 쓰였다(heavy active 최대 4).
- 사진 준비 중앙값: before 57.6·52.9(평균 55.3, 두 회차 차이 4.7초), after 43.0·45.7(평균 44.4, 차이 2.7초). 평균 차이 **−10.9초(−20%)**로 before 두 회차 차이 4.7초보다 크다.
  최대값도 before 평균 61.9 → after 44.8(−28%).
- **기준 충족 → 남은 메모리 기준 제한을 유지한다. 운영 반영은 후보이고 별도 승인 뒤에 한다**(이 PR은 운영 배포 안 함).
- 대가: cgroup 남은 메모리 최저가 약 6MiB 줄었다(341.1·342.2 → 335.6·336.2), 컨테이너 최대도 약 6MiB 늘었다(499.4·498.4 → 504.9·504.5).
  안전선 200MiB와 거리가 멀다. PSI cpu 최대는 before 88.47·86.81, after 82.98·86.64로 더 오르지 않았고, 조회 p95도 431~554ms 범위 안이다.
- 거절 이유가 바뀐 모양: before의 `busy`(3·4건)와 `backfill_running`(1건)이 after에서 0이 됐고, `wait_timeout`이 6·8 → 14·13으로 늘었다.
  설계 1절대로 이 변경은 `busy`만 줄인다 — after는 4곳이 모두 자리를 받으니 첫 응답은 모두 `wait_timeout`(Retry-After 8초)이고, before는 앞 2곳만 자리를 받고 나머지 2곳은 `busy`(Retry-After 30초)를 받아 뒤 대기열에서 찾았다(로그 "뒤에서 찾기 시간", 실행기 대기 0~9.3초).
  준비 시간이 짧아진 것은 이 차이(30초 대신 8초 뒤 다시 묻기, 뒤 대기열 대기 없음)로 설명된다 — 원자료 회차당 표본이 적어 기여를 나눠 재지는 않았다.

### CPU 조건(50.0)이 PSI cpu 83~88%에서도 통과한 까닭 — 코드는 맞게 읽었다

- 앱이 읽는 값과 요약 표의 값은 **같은 파일**이다: 앱 컨테이너는 `memory.max`가 숫자(801112064)라 `CgroupHostResources.pressure`가 cgroup `cpu.pressure`의
  `some avg10`을 읽고, `run_t83.py`의 표본도 `/sys/fs/cgroup/cpu.pressure`다(`psi_cpu`). 조건은 `MemoryHeadroomGate.decide`의 `cpuPressure > maxCpuPressure`이면 `CPU_PRESSURE`로, 비교 방향은 맞다.
- 판단은 **기본 자리가 찬 순간에 한 번** 일어난다. 판단마다 로그는 없고(지표 `trova.heavy.extra`만 셈), 시각은 사진 검색 로그(완료 시각 − 합계)로 잡았다.
  - r2-after: 4곳이 14:50:36.6에 함께 시작. cgroup.jsonl(5초 간격)의 cpu.pressure some avg10은 14:50:33 **6.72** → 14:50:39 25.75 → 최대 82.98(14:51:07).
  - r3-after: 4곳이 14:58:05.8에 함께 시작. 14:58:03 **5.69** → 14:58:08 31.11 → 최대 86.64(14:58:40).
  - 즉 판단 시점의 값은 6 안팎으로 50 밑이었고, 83~88은 **자리를 준 뒤** 4곳이 돌던 동안의 단계 최대다. 요약 표의 "PSI cpu 최대"는 단계 전체 최대라 판단 시점 값이 아니다.
- 그래서 지적할 것은 코드 오류가 아니라 조건의 성질이다:
  - avg10은 10초 지수 평균이라 늦게 오르고, 판단은 1초 묶음 값을 보므로 **한꺼번에 몰린 요청은 몰리기 전 값으로 모두 받는다**. CPU 조건은 "이미 바쁠 때 더 주지 않기"이지 몰림이 만들 부하를 미리 막지 못한다. 이 폭은 하드 상한 4(더 준 자리 2)가 막는다.
  - 이번 실험에서는 PSI가 50을 넘은 동안 기본 자리가 찬 적이 없어 **막는 쪽 가지(`cpu_pressure`)는 한 번도 실행되지 않았다**(시험 `MemoryAwareHeavyWorkLimiterTest`에서만 확인). 50은 여전히 잠정값이다.
  - design.md "알려진 한계"(CPU quota 대기가 cgroup `cpu.pressure`에 안 잡힐 수 있음)는 이 환경(맥 Docker)에서는 해당하지 않았다 — 포화 때 cgroup PSI가 80대로 올랐다.

### 사진 새 검색 시간 나누기 (로그 `장소 사진 새 검색 시간`·`뒤에서 찾기 시간`)

사진이 있는 3곳(placeId 1·3·4, placeId 2는 매번 사진 0장)의 단계별 합, ms. before는 앞 2곳 + 뒤 대기열 2곳, after는 4곳 모두 앞에서 찾았다.

| 회차 | 이미지 받기 | 줄이기 | Gemini | 검색 1건 합계 범위 |
|---|---|---|---|---|
| r1-before | 41,651 | 22,889 | 21,827 | 9,192~49,507 |
| r2-after | 53,030 | 23,099 | 22,630 | 40,603~40,733 |
| r3-after | 62,895 | 21,097 | 25,138 | 45,110~45,574 |
| r4-before | 33,132 | 24,658 | 23,678 | 18,129~43,094 |
| 합(12건) | **190,708** | 91,743 | 93,273 | |

- 가장 큰 단계는 **이미지 받기**(줄이기·Gemini의 약 2배). 미리 정한 규칙대로 다음 개선 후보는 받기 병렬·받는 장 수 줄이기다.
  검색 1건의 받기 시간은 2.3~26.5초로 크게 흔들린다(카카오 이미지 서버·네트워크). after에서 받기 합이 큰 것은 4곳이 동시에 받아서다(검색 1건 합계는 40~46초로 고르다).
- 앞 검색에는 이름 보정 약 4~5초가 매번 있고, 뒤에서 찾기는 0.1~0.3초다.

### 한계

- 표본이 작다: 회차당 사진 4곳, 같은 4곳(placeId 1~4)을 before·after 2회씩. 사진 준비 시간은 회차당 4개 값의 중앙·최대다. 차이(−10.9초)가 before 두 회차 차이(4.7초)보다 크다는 미리 정한 기준만 충족한 것이고 통계 검정은 아니다.
- 분석 0인 단계라 "사진 더 준 자리 + 분석 파이썬"이 겹치는 경우는 재지 않았다(남은 메모리 최저 335MiB라 안전선 200과 멀었다). 그 경우의 안전선은 여전히 설계 계산(추정)에 기댄다.
- 맥 Docker(cgroup 상한, CPU quota) 결과다. 운영 VM은 상한 없는 `/proc/meminfo`·`/proc/pressure/*`를 읽는다 — 운영 반영 때 같은 지표(`trova.heavy.extra{outcome}`)로 다시 본다.

## 수정 1 — 검증 중간 지적 반영 (2026-12-12)

사용자가 이 PR의 병합·운영 배포를 미리 승인해서, 운영에 들어가도 원래 되던 것이 나빠지지 않게 고쳤다. 검증(높음 0·중간 2·낮음 4)의 중간 두 개와 낮음 하나를 반영했다.
- **힙 여유 조건 추가(중간 2)**: 안전선 200MiB는 서버(cgroup) 메모리만 보고 JVM 힙(-Xmx144m, `ExitOnOutOfMemoryError`)은 보지 않았다. 더 준 자리로 사진 검색이 겹쳐 힙이 차면 앱 전체가 내려간다.
  그래서 더 줄 때 **힙 여유(힙 영역 중 상한이 가장 큰 곳 = Serial의 Tenured, 상한 − 사용) ≥ `APP_HEAVY_PHOTO_MIN_HEAP_FREE_MIB`(기본 16)**을 함께 본다(`JvmHeapHeadroom`, 지표 outcome `low_heap`, 못 읽으면 `unreadable`).
  전체 힙(144MiB)이 아니라 Tenured(96MiB)를 보는 까닭은 GC 로그에서 찬 쪽이 Tenured라서다(young 44MiB는 GC마다 비워짐).
  - 근거(`raw/abba2-mac/r*-gc.log`, Tenured 사용 MiB): 사진 시작 전 64.3·64.3·64.3·59.5 → 사진 창 안 최고 68.4·72.1·68.6·63.1(r1~r4). 증가 +4.1·+7.8·+4.3·+3.7(r4는 검색 끝 직후까지 +8.8), 검색 1건당 약 2MiB. young GC 한 번의 승격 최대 4.1MiB(r2 GC 214). 여유 최저 23.9MiB(r2).
  - 16 = 회차 증가 최대 8.8 + 승격 최대 4.1 = 12.9보다 크게. 2차 ABBA 여유 최저 23.9보다 작아서 측정한 동작(after `allow` 2)은 그대로이고, Tenured가 80MiB를 넘으면 더 주지 않는다.
- **ADR 0066 갱신(중간 1)**: "갱신: 남은 메모리 기준 더 준 자리" 절에 조건 4개·기본값·끄는 법(`APP_HEAVY_PHOTO_MEMORY_AWARE=false`)·측정 근거(PR #646, 2차 ABBA 숫자)와 기본 `true` 유지 근거(사용자 사전 승인 + 판정 기준 충족 + 힙 조건으로 남은 위험을 기본 2로 되돌림)를 적었다.
- **extra 지표 부풀림(낮음)**: 뒤 작업(`acquire`)이 0.1초마다 다시 볼 때마다 `trova.heavy.extra`를 셌다. 이제 한 번 기다림에서 처음 판단만 센다(판단 자체는 매번 다시 해서 자리를 받는 동작은 같다).
  2차 ABBA after의 `allow` 2는 요청 쪽 판단이라 이 변경과 무관하다.
- 시험: `MemoryAwareHeavyWorkLimiterTest` +5(힙 여유 기준 아래·같음·못 읽음·음수 설정·뒤 작업 한 번만 셈), `JvmHeapHeadroomTest` 4(가장 큰 영역·상한 없는 영역 건너뜀·없으면 빈 값·지금 JVM), `CgroupHostResourcesTest` +1, `HeavyWorkLimitsYamlTest` 키 1개.
  수정 전 코드에서 새 시험은 컴파일 오류(`heapFreeBytes`·`JvmHeapHeadroom`·5인자 생성자 없음)로, 구현 뒤 남은 '한 번만 셈' 시험은 6 ≠ 1로 실패했다.
  변형 검사(모두 되돌림): 힙 조건 제거 → 1개 실패 / `<` → `<=` → 1개 실패 / 힙 못 읽으면 ALLOW → 1개 실패 / 다시 볼 때도 세기 → 1개 실패.
- 남긴 낮음 지적(이번에 고치지 않음): cgroup 경로가 `/sys/fs/cgroup` 루트로 고정(cgroup 네임스페이스 없는 컨테이너에서는 호스트 루트를 읽을 수 있다 — 운영 VM은 상한 없는 `/proc` 경로라 해당 없음), CPU PSI avg10이 늦게 오름(하드 상한 4가 폭을 막음), 여러 스레드가 동시에 더 준 자리를 다투는 경합 시험과 스프링 조립(빈 생성) 시험이 없음.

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

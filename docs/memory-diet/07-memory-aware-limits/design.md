# 7단계 설계 — 사진 새 검색 제한을 남은 메모리 기준으로 (T83)

작성 2026-12-12. 근거는 맥 Docker 한계 측정(`raw/limit-mac/summary.md`, 매니저가 맥에서 만든 원자료 — 요약은 [README "한계 측정"](README.md#한계-측정-2026-12-12-맥-docker)).
범위: 사진 새 검색(`photoWorkLimiter`) 하나. 분석 동시 수·대기열 구조는 바꾸지 않는다(측정에서 CPU가 먼저 한계).

## 1. 사진 새 검색이 왜 거의 다 503이었나 (코드 기준)

사진 응답 503은 본문 code가 모두 `HEAVY_WORK_BUSY`다(`HeavyWorkRejectedException.CODE`). 그런데 그 503이 나오는 길은 셋이고, 응답만으로는 구분되지 않는다.
구분은 Prometheus `trova.heavy.rejected{lane="photo",reason=...}`로만 된다.

| reason | 조건 (코드) | Retry-After |
|---|---|---|
| `busy` | 기본 자리 **2개**(`app.heavy-limits.photo.max-concurrent=2`, `HeavyWorkLimitsConfig.photoWorkLimiter`)가 다 차 있고 **50ms**(`wait-ms`) 기다려도 안 남 → `PlacePhotoService.sharedKakaoPhotos`가 저장된 옛 사진이 없으면 거절하고 뒤 대기열(`PhotoBackfillQueue`, 4)에 넣음 | 30초 |
| `wait_timeout` | 자리를 **받았지만** 검색이 `request-wait-ms` **2초** 안에 끝나지 않음(`awaitSearch`). 검색은 실행기에서 끝까지 돌아 저장된다 | 8초 |
| `backfill_running` | 같은 장소를 뒤 작업이 찾는 중 | 30초 |

자리가 금방 차는 까닭:
- 자리는 **검색이 끝날 때까지** 잡혀 있다. 요청이 2초 만에 503(wait_timeout)으로 끝나도 검색(카카오 이미지 최대 12장 받기·줄이기 + Gemini)은 실행기에서 계속 돌며 자리를 쥔다. 0.125 CPU에서 이 검색은 수십 초다.
- 뒤 대기열 작업자도 **같은 자리**를 쓴다(`HeavyWorkLimiter.acquire`). 거절된 장소가 대기열에 들어가면 자리가 나는 대로 뒤 작업이 그 자리를 다시 잡는다.
- 그래서 사진 사용자가 2명뿐이어도(표의 p2) 진행 중 검색 1~2개 + 뒤 작업 1개면 다음 요청은 `busy`다.

분석 중이라서 막는 조건은 **없다** — 제한기는 사진 새 검색만 세고 분석·메모리를 보지 않는다. 메모리가 230~300MiB 남아 있어도 거절한 것은 "개수 2" 때문이다.

**주의(해석의 한계)**: 표의 사진 성공 0~1건은 `busy`와 `wait_timeout`이 섞인 결과다. 0.125 CPU에서 새 검색은 2초 안에 거의 끝나지 않으므로, 자리를 받은 요청도 첫 응답은 대부분 `wait_timeout` 503이다(다시 물으면 저장된 결과로 200). 남은 메모리 기준은 **`busy`만 줄인다.** 원자료에서 reason별 수를 보고 ABBA 판정에 쓴다 — `wait_timeout`이 대부분이면 이 변경의 효과는 "첫 응답 성공"이 아니라 "뒤에서 끝나 저장되는 검색 수·`busy` 거절 감소"로 나타난다.

## 2. 설계

기본 자리는 지금처럼 늘 주고, 그 위는 서버 상태를 보고 준다.

```
요청이 자리를 원함
 ├─ 기본 자리(max-concurrent=2) 남음 → 준다 (서버 값을 읽지도 않음)
 ├─ 기본이 참 → 더 준 자리 < 하드 상한(hard-max=4 − 2)?
 │     └─ 남은 메모리 ≥ 200MiB  그리고  힙(Tenured) 여유 ≥ 16MiB(수정 1)
 │        그리고  PSI memory some avg10 ≤ 1.0%  그리고  PSI cpu some avg10 ≤ 50%
 │          → 더 준다 (지표 trova.heavy.extra outcome=allow)
 │        아니면 / 값을 못 읽으면 → 더 주지 않음 (outcome=low_memory|low_heap|memory_pressure|cpu_pressure|unreadable|hard_max)
 └─ 그래도 없으면 → 지금처럼 기본 자리를 50ms 기다린 뒤 503 + Retry-After(reason=busy)
```

- 남은 메모리(`CgroupHostResources`): cgroup v2 `memory.max`가 숫자면 `memory.max − memory.current + memory.stat inactive_file`(한계 측정이 "남은 메모리"로 잰 정의와 같다). `max`이거나 파일이 없으면 `/proc/meminfo` MemAvailable — 운영(VM, systemd 서비스, 루트 cgroup에 상한 없음)은 이 값이고 `HostProcMetrics`(ADR 0042)가 지표로 내는 값과 같다.
- 압박: 메모리 상한이 걸린 cgroup이면 그 cgroup의 `memory.pressure`·`cpu.pressure`, 아니면 `/proc/pressure/memory`·`cpu`. 같은 파일은 1초에 한 번만 읽는다. 기본 자리가 차 있을 때만 읽으므로 평소엔 읽지 않는다.
- 뒤 대기열 작업도 같은 판단으로 더 준 자리를 쓴다. 기다리는 요청이 있으면 지금처럼 양보한다.
- 실행기(`photoSearchExecutor`) 스레드 수 = 하드 상한(끄면 기본 상한) — 쉬면 30초 뒤 없어진다.
- 끄기: `APP_HEAVY_PHOTO_MEMORY_AWARE=false`(또는 `hard-max ≤ max-concurrent`)면 T83 전 코드와 같은 고정 2개, 서버 값도 읽지 않는다.

### 값과 근거

| 설정(환경 변수) | 기본 | 근거 |
|---|---|---|
| `APP_HEAVY_PHOTO_MEMORY_AWARE` | `true` | 실험 브랜치의 "후" JAR가 환경 변수 없이 새 동작이 되게. 2차 ABBA 뒤 사용자가 병합·운영 배포를 미리 승인해, 힙 조건을 넣고 `true` 유지(ADR 0066 갱신 절, 6절) |
| `APP_HEAVY_PHOTO_HARD_MAX` | `4` | 지금 값의 2배. 3단계(ADR 0066) 이전의 Humongous·Full GC는 사진 요청이 겹쳐 힙 144MiB가 찼던 것 — 지금은 줄여 읽기로 배열이 512KiB 밑이지만 힙 상한은 그대로라 한꺼번에 많이 풀지 않는다. 늘려 볼 근거가 생기면 ABBA 뒤에 |
| `APP_HEAVY_PHOTO_MIN_FREE_MIB` | `200` | 아래 계산 |
| `APP_HEAVY_PHOTO_MIN_HEAP_FREE_MIB` | `16` | 6절(수정 1) — 2차 ABBA GC 로그 Tenured 증가 최대 8.8 + 승격 최대 4.1MiB보다 크게, 여유 최저 23.9MiB보다 작게 |
| `APP_HEAVY_PHOTO_MAX_MEMORY_PRESSURE` | `1.0` | 측정 전 단계에서 PSI memory 0. 0이 아니면 이미 회수(reclaim)로 멈추기 시작한 것 — 그때는 더 주지 않는다 |
| `APP_HEAVY_PHOTO_MAX_CPU_PRESSURE` | `50.0` | 아래 "CPU" — 잠정값 |

**안전선 200MiB 계산**

- 사진 새 검색 1건이 컨테이너에 더하는 메모리: 이미지·Gemini 요청 버퍼는 **힙 안**이다(힙 `-Xmx144m` 고정, 이미지는 길이 4MiB 상한·디코딩 배열 512KiB 미만으로 줄여 읽음 — ADR 0066). 힙 밖은 스레드 스택 256KiB(`-Xss256k`)·TLS·이미지 디코더 네이티브 버퍼로 수 MiB. 힙이 아직 다 커밋되지 않았으면 커밋이 늘 수 있다. 그래서 1건당 **최대 30MiB**로 넉넉히 잡는다(추정 — 측정 원자료의 java RSS 표본으로 ABBA에서 확인할 것).
- 더 준 자리에서 사진이 쓰는 동안 새 분석 파이썬(yt-dlp·ffmpeg)이 하나 뜰 수 있다: 1건 약 **110MiB**(4단계 가짜 분석 모형, 실제 측정에서 컨테이너 최대가 분석 수에 따라 546→622MiB).
- 200 = 분석 파이썬 1개(110) + 더 준 사진 2건(60) + 여유(30). 남은 메모리가 200 이상일 때만 더 주면, 더 준 사진 2건과 새 분석 1개가 겹쳐도 약 0MiB 위에서 멈추고 OOM(스왑 0, 컨테이너 764MiB·운영 956MiB)까지 가지 않는다.
- 측정의 최저 남은 메모리는 **229MiB**(u25-a2-p2)·255~306MiB — 측정한 단계에서는 메모리 조건이 거의 늘 열린다. 의도한 것이다: 지금 병목은 메모리가 아니고, 안전선은 분석이 3개 이상 겹칠 때(남은 메모리가 200 밑) 사진을 기본 2로 되돌리는 안전장치다.
- 판단은 1초 묶음 값을 보므로 1초 안에 두 건이 같은 값을 보고 둘 다 받을 수 있다 — 하드 상한(더 준 자리 2)이 그 폭을 막는다.

**CPU를 조건에 넣은 이유와 값**

- 측정: 사용자 100에서 CPU가 0.125 코어 대비 155%로 포화되자 분석 끝 시간이 2~3배(중앙 85~132초 → 201초)로 늘었다. OOM·메모리 압박은 0. 즉 **CPU가 먼저 한계**다.
- 사진 새 검색도 CPU를 쓴다(이미지 디코딩·줄이기·JSON). CPU가 포화일 때 사진을 더 받으면 메모리가 남아도 분석과 조회가 더 느려지고, 더 받은 사진도 2초 안에 못 끝나 `wait_timeout` 503이 될 뿐이다.
- 그래서 메모리 조건에 **CPU 압박 조건을 더한다**(CPU만 보는 방식은 아래에서 버림). 값 50%는 **잠정값**이다: 위 요약 표에 CPU PSI가 없다(원자료 `results.json`의 CPU PSI 칸에 있음). ABBA 전에 원자료에서 u50(62~91%, 분석 정상) 단계와 u100(포화) 단계의 cgroup `cpu.pressure` some avg10을 보고, 두 값 사이로 `APP_HEAVY_PHOTO_MAX_CPU_PRESSURE`를 맞춘다.
- 알려진 한계: CPU 상한(quota)으로 멈춘 시간이 cgroup `cpu.pressure`에 잡히는지는 커널마다 다르다. 복제(Docker)에서 포화인데 CPU PSI가 낮게 나오면 이 조건은 열린 채로 남는다 — 원자료의 throttled 비율과 같이 볼 것. 운영 VM은 quota가 아니라 steal이라 `/proc/pressure/cpu`가 대기를 잡는다.

### 버린 방법

| 방법 | 버린 이유 |
|---|---|
| 고정 개수만 늘리기(2 → 4) | 가장 단순하지만 분석 3개 이상이 겹쳐 남은 메모리가 줄 때도 4개를 준다. 스왑 0·`ExitOnOutOfMemoryError`라 넘치면 서버가 죽는다. 안전선 아래에서 2로 돌아가는 장치가 없다 |
| CPU 기준만 | 측정에서 먼저 막힌 것은 CPU라 그럴듯하지만, 죽는 위험(OOM)은 메모리에서 온다. CPU는 느려질 뿐이다. CPU는 "늘리지 않을 조건"으로만 더했다 |
| 대기열(요청을 줄 세워 기다리게) | 과업 범위 밖(대기열 구조 변경 안 함). 이미 요청은 2초만 기다리고 뒤 대기열(4)이 거절분을 해 둔다 — 더 기다리게 하면 앱 시간 초과(10초)·Tomcat 스레드만 붙잡는다(#603) |
| `request-wait-ms`를 늘리기 | `wait_timeout` 503은 줄겠지만 요청 스레드를 오래 잡는다(#603에서 5초여도 503 p95 7~9초라 2초로 줄인 값). 이 단계 범위 밖 — reason 분포를 본 뒤 따로 |
| 분석 동시 수도 메모리 기준으로 | CPU가 먼저 포화(사용자 100에서 분석 끝 2~3배). 늘려도 이득이 없다 |

## 3. 지표 (ABBA에서 볼 것)

- `trova.heavy.extra{lane="photo",outcome}` — 기본 자리가 차서 더 줄지 본 결과. `allow`가 0이면 변경이 효과 없었던 것(어느 조건에 막혔는지 outcome으로).
- `trova.heavy.max.hard{lane="photo"}` — 4(끄면 2).
- 기존 `trova.heavy.rejected{reason}` — `busy`가 줄었는지. `wait_timeout`은 이 변경과 무관.
- 기존 `trova.heavy.active` — 3·4가 보이는지.

## 4. 시험

- `limits/MemoryAwareHeavyWorkLimiterTest`(11): 안전선 위 → 하드 상한까지, 안전선 아래·같을 때, 메모리 압박·CPU 압박, 값을 못 읽을 때 기본만, 돌려준 뒤 다시 판단, 뒤 작업, 끄면 지금과 같음(서버 값도 안 읽음), 기본 자리가 남으면 안 읽음, 잘못된 설정.
- `limits/CgroupHostResourcesTest`(3): cgroup 상한(− 사용 + inactive_file), `max`·없음 → `/proc`, 못 읽으면 빈 값.
- `HeavyWorkLimitsYamlTest`: 키·환경 변수·기본값이 코드 `@Value` 기본값과 같음. `PhotoSearchExecutorTest`: 스레드 수 = 하드 상한.
- 변경 전 코드(2df8148e)에서: 새 시험은 컴파일 오류 17개로 실패(`HostResources`·`MemoryHeadroomGate`·하드 상한 생성자 없음).
- 변형 검사(모두 되돌림): 안전선 비교 뒤집기(`<` → `>`) → 6개 실패 / 안전선 조건 제거 → 3개 실패 / 하드 상한 제거(더 줄 자리 = hard-max)와 못 읽으면 ALLOW를 한 번에 → 3개 실패(하드 상한 시험 2개, 못 읽음 시험 1개 — 각 변형을 서로 다른 시험이 잡음).

## 5. 결정 — 유지(운영 반영 후보) (2026-12-12, ABBA 2차)

근거: [README "ABBA 2차 결과와 판정"](README.md#abba-2차-결과와-판정-2026-12-12-14391509-맥-docker), 원자료 `raw/abba2-mac/`(맥 Docker, 사진 4곳 동시·분석 0, 같은 JAR a5e10bcc로 before=`APP_HEAVY_PHOTO_MEMORY_AWARE=false`·after=`true`).

- after 두 회차 모두 `trova.heavy.extra{outcome="allow"}` 2, 다른 outcome 0, heavy active 최대 4. 사진 준비 중앙값 before 57.6·52.9 → after 43.0·45.7(평균 −10.9초, −20%)로 before 두 회차 차이(4.7초)보다 커 미리 정한 기준을 충족했다.
- 대가는 cgroup 남은 메모리 최저 약 6MiB(341·342 → 336·336), OOM·조회 503 0, PSI cpu 최대는 오르지 않음(before 88.47·86.81, after 82.98·86.64).
- 1절의 "`busy`만 줄인다"가 원자료로 확인됐다: before `busy` 3·4 → after 0, `wait_timeout`은 6·8 → 14·13(모두 자리를 받아 첫 응답이 2초 대기 503).
- 그래서 남은 메모리 기준 제한(기본 2 + 하드 상한 4, 안전선 200MiB, PSI memory 1.0%, PSI cpu 50%)을 **유지**한다. 기본 `true`는 이 브랜치 그대로 두고, **운영 반영은 별도 승인 뒤**에 한다(→ 이후 사용자가 병합·운영 배포를 미리 승인, 힙 조건을 더해 반영 — 6절).
- CPU 조건(50%)에 대해 알게 된 것: 판단은 기본 자리가 찬 순간 한 번이고 avg10은 늦게 오른다. 2차에서 4곳이 함께 시작한 순간의 cgroup `cpu.pressure` some avg10은 6.72·5.69였고 83~88%는 자리를 준 뒤의 값이다 — 코드는 맞게 읽었다.
  CPU 조건은 "이미 바쁠 때 더 주지 않기"이고 몰림이 만들 부하는 하드 상한이 막는다. 막는 가지(`cpu_pressure`)는 실험에서 한 번도 실행되지 않아 50은 여전히 잠정값이다. 위 2절 "알려진 한계"(quota 대기가 PSI에 안 잡힘)는 맥 Docker에서는 해당하지 않았다(포화 때 80대).
- 남은 일: 운영 반영 때 `/proc/pressure/cpu`(steal)·MemAvailable 기준으로 같은 지표를 다시 보기, 분석이 겹칠 때의 안전선 확인, 사진 검색에서 가장 큰 단계인 이미지 받기(12건 합 190.7초, 줄이기 91.7초·Gemini 93.3초) 줄이기.

## 6. 수정 1 — 힙 여유 조건, extra 지표 한 번만 세기 (2026-12-12, 검증 지적)

안전선 200MiB는 서버 메모리만 봐서, 서버가 넉넉해도 JVM 힙(-Xmx144m, `ExitOnOutOfMemoryError`)이 차면 앱이 내려가는 경우를 막지 못했다(검증 중간 2). 그래서 더 줄 때 남은 메모리 다음에 **힙 여유 ≥ 16MiB**를 본다(`MemoryHeadroomGate` → `HostResources.heapFreeBytes()` → `JvmHeapHeadroom`). 힙 여유는 힙 영역 중 상한이 가장 큰 곳의 상한 − 사용이다. Serial(-Xmx144m)은 Tenured 96MiB, G1은 Old Gen이다. 2차 ABBA GC 로그에서 Tenured는 사진 전 59.5~64.3MiB, 사진 창 최고 72.1MiB(여유 최저 23.9)였고 4곳 동시 증가 최대 7.8MiB(검색 끝 직후까지 8.8), young GC 한 번 승격 최대 4.1MiB였다. 16은 둘의 합(12.9)보다 크고 측정 최저 여유보다 작아, 측정한 동작은 그대로 두면서 다른 일로 Tenured가 80MiB를 넘었을 때만 기본 2로 되돌린다. Tenured 사용에는 Full GC 전 죽은 객체도 들어 있어 덜 주는 쪽으로 틀린다. 또 뒤 작업이 0.1초마다 다시 볼 때 `trova.heavy.extra`를 매번 세던 것을 한 번 기다림에 처음 한 번만 세게 했다. 기본 `true` 유지 근거와 끄는 법은 ADR 0066 갱신 절, 숫자·시험·남긴 낮음 지적은 [README "수정 1"](README.md#수정-1--검증-중간-지적-반영-2026-12-12).

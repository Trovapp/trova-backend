# 서버 메모리 아끼기 1단계 — JVM·glibc 실행 옵션만 바꿔 보기 (#591, T55)

구현 코드는 그대로 두고 **java 실행 옵션과 glibc 환경 변수만** 바꿨다. 같은 복제 환경에서 메모리와 응답을 전후로 비교했다.
0단계 기준은 [00-baseline](../00-baseline/README.md)에 있다. 모든 복제 숫자의 조건은 0.125 CPU, CPU 2개 노출, 가짜 외부 API, 메모리 상한 764MiB, 맥 arm64 Docker, **java에만 THP 끔(운영과 같은 조건)**이다.
복제 java에는 `-XX:NativeMemoryTracking=summary`가 켜져 있어([compose.yml:101](reproduce/compose.yml)) 모든 복제 RSS에 NMT 자체 비용(몇 MiB, 크기는 따로 재지 않음)이 들어 있다. 운영은 NMT를 켜지 않는다. 모든 설정에 똑같이 들어가므로 설정 사이 차이에는 영향이 작다.

## 핵심 발견 — 옵션은 메모리만 줄이고, 버티는 사용자 수 문제는 사진 경로에 있다

- **사진 API가 0.125 CPU에서 끝나지 않는다.**
  - 1 CPU 예열(3명)에서는 사진 요청 6~9건이 모두 성공했고 p95는 5.6~6.8초였다.
  - 0.125 CPU 부하 단계에서는 사진 요청이 거의 전부 앱의 10초 시간 초과에 걸렸다(10명 단계에서 회차당 14~21건, 여섯 회차 합 98건 중 97건).
  - 사진 한 번에 1200×900 이미지를 최대 12장 받아 디코딩·축소한다. CPU가 1/8이 되면 한 건이 10초를 넘는다.
- **사진 디코딩이 힙을 채워 긴 GC 멈춤을 만든다.**
  - 디코딩된 이미지 한 장(약 4MiB)은 G1에서 Humongous 할당이 된다. c1 기준 첫 실행 2회차의 GC 로그에는 Humongous 줄이 186개 있었다.
  - 그 결과 힙 144MiB가 차서 Full GC가 났다. 같은 회차 0.125 CPU에서 Full GC 한 번이 **16.1초, 27.0초** 걸렸다.
  - 이 동안 홈·여행 상세 같은 가벼운 요청도 같이 멈췄다. 25명 이상 단계에서는 home·trip 요청도 30초 시간 초과가 났다.
  - 0단계에서 "사진·공유를 섞으면 3~10 VU에서 java가 끝났다"(B-2)와 같은 원인이다. 이번에는 상한 764MiB·THP 끔 조건이라 java가 죽지 않고 느려지기만 했다(앱 종료 0회).
- **결론**: 0.125 CPU 복제에서는 어느 옵션이든 사진이 섞인 사용자 흐름을 **10명에서도 깨끗하게 버티지 못한다**(응답 없음 8~14%).
  옵션으로 메모리는 최대 약 67MiB(13%) 줄었다. 하지만 버티는 사용자 수는 거의 바뀌지 않았다. 그래서 **3단계(사진·분석 동시 제한, 빠른 거절)를 1순위로 올린다**.

## 한눈 요약 (두 번째 실행, 같은 설정 2회, ABBA 순서 c1 c4 c5 c5 c4 c1)

| 설정 | 바꾼 것 | 예열 뒤 쉼 RSS (MiB) | 25명 단계 RSS | 10명: 요청·응답 없음 | 25명: 요청·응답 없음 | 멈춘 단계 | 부하 중 GC 최대 멈춤 | 판정 |
|---|---|---|---|---|---|---|---|---|
| c1 기준 | G1(운영과 같음) | **511 / 507** | 537 / 527 | 190·25(13%) / 196·22(11%) | 344·144(42%) / 392·81(21%) | 25명 | 5.6~10.9초 | 기준 |
| c4 | 아레나 2 + SerialGC + 코드 캐시 80m + 메타스페이스 상한 256m | 491 / 482 (−23) | 515 / 494 | 216·18(8%) / 183·26(14%) | 428·80(19%) / 408·76(19%) | 50명 | 5.9~**36.8초** | 메모리 조금↓, GC 멈춤↑ — 보류 |
| c5 | c4 + C1만 컴파일(`TieredStopAtLevel=1`) | **441 / 444 (−67, −13%)** | 462 / 460 | 205·26(13%) / 240·24(10%) | 415·53(13%) / 422·79(19%) | 50명 | 14.1~29.0초 | **조건부 추천**(아래 위험 참고) |

- 응답 없음은 30초 시간 초과(사진은 앱과 같은 10초)를 뜻한다. **5xx는 모든 회차에서 0건, 4xx·429·503도 0건**이었다.
- **p95는 비교에 쓰지 못했다.** 모든 설정·단계에서 p95가 19~30초로, 시간 초과 상한에 붙어 있다. 그래서 응답 없음 수와 멈춘 단계로 비교했다.
  - 10명 p50(ms): c1 3,292 / 3,500, c4 2,126 / 3,498, c5 2,002 / 3,518.
- "멈춘 단계"는 응답 없음이 20% 이상이 되어 다음 단계로 가지 않은 단계다. 50명에서는 c4·c5 모두 41~56%였다.
  - **25명 대 50명 차이는 개선 근거로 쓰지 않는다.** c1이 25명에서 멈춘 회차는 81/392=20.7%, c5가 25명을 통과한 회차는 79/422=18.7%로 둘 다 20% 경계 바로 옆이다. 같은 c1 안에서도 회차 차이(42% 대 21%)가 설정 사이 차이보다 크다.
- 원본: [raw/replica/summary.md](raw/replica/summary.md), [stages·meta](raw/replica/), 실행 로그 [run_all.log](raw/replica/run_all.log).

### 첫 실행(다섯 설정)의 예열 뒤 메모리 — 아레나·SerialGC 단독 효과

첫 실행(2026-12-02 19:30, 92분)은 **집계 버그로 10명 단계에서 모두 잘못 멈췄다**(아래 "측정 도구 수정" 참고).
예열 뒤 쉼 메모리는 버그와 무관하므로 단독 효과를 보는 데 쓴다. 원본은 [raw/replica-attempts/1-20261202-1930](raw/replica-attempts/1-20261202-1930/summary.md)에 있다. 그 표의 "요청 0"·"100% 멈춤"은 버그 값이고, 다시 계산한 비율은 [그 폴더의 README](raw/replica-attempts/1-20261202-1930/README.md)에 있다.

| 설정 | RSS (2회) | NMT | NMT 밖 | 판정 |
|---|---|---|---|---|
| c1 기준(G1) | 495 / 495 | 458 / 459 | 37 / 36 | 기준 |
| c2 `MALLOC_ARENA_MAX=2` | 483 / 489 (−6~−12) | 455 / 461 | 29 / 28 | **효과 작음** — THP를 끄면 0단계의 −140MiB가 −6~−12MiB로 줄었다 |
| c3 c2 + SerialGC | 490 / 487 | 426 / 434 | 64 / 53 | **탈락**: NMT의 GC 영역 40MiB가 사라졌지만, NMT 밖이 25~35MiB 늘어 RSS가 거의 같다 |
| c4 c3 + 코드 캐시·메타스페이스 상한 | 474 / 465 | 413 / 411 | 62 / 54 | 두 번째 실행에서 다시 잼 |
| c5 c4 + C1만 | 426 / 423 | 392 / 391 | 34 / 32 | 두 번째 실행에서 다시 잼 |

두 실행의 c1 값이 495와 507~511로 다르다(두 번째 실행은 사진 경로 예열이 추가됐다). 그래서 **비교는 같은 실행 안에서만** 한다.

### 메모리가 어디서 줄었나 (두 번째 실행, 예열 뒤 쉼, MiB, 2회 평균)

| 영역 (NMT) | c1 | c4 | c5 | c5 − c1 |
|---|---:|---:|---:|---:|
| 힙 | 144 | 144 | 144 | 0 |
| 클래스·메타 | 155 | 155 | 143 | −12 (C1만 쓰면 프로파일 정보가 줄어든다) |
| 코드 | 43 | 45 | 34 | −9 |
| GC 자료구조 | 40 | 0 | 0 | −40 (G1 → Serial) |
| NMT 합 | 467 | 429 | 404 | −63 |
| NMT 밖(malloc 아레나 등) | 42 | 59 | 38 | −4 |
| **RSS** | **509** | **487** | **442** | **−67** |

RSS 평균은 반올림 전 원값([summary.json](raw/replica/summary.json))으로 계산했다: c1 (511.4 + 507.0) / 2 = 509.2, c5 (440.6 + 443.6) / 2 = 442.1, 차이 −67.1. 위 표의 회차 값 441·444는 이 원값을 반올림한 것이라, 반올림한 값끼리 평균하면 442.5가 된다. NMT 행은 영역별로 반올림해 합이 RSS와 1MiB 다를 수 있다.

SerialGC로 GC 영역 40MiB가 사라져도, c4는 NMT 밖이 17MiB 늘어 RSS가 23MiB만 줄었다. 첫 실행 c3에서도 같은 현상이 보였다.
c5에서는 C1만 쓰면서 NMT 밖도 c1 수준으로 돌아왔다. 원인(C2 컴파일러 스레드의 malloc 등)은 확인하지 못했다.

## 운영에 넣을 최종 추천 옵션 (조건부)

운영 `ExecStart`에 이미 `-XX:+UseG1GC`가 있다. 그래서 `JDK_JAVA_OPTIONS`로 `-XX:+UseSerialGC`만 더하면 두 GC가 부딪혀 java가 뜨지 않는다. `ExecStart`를 통째로 바꿔야 한다.

**새 drop-in을 더하지 않고 기존 `gc.conf`를 고친다.**
- 운영 drop-in 폴더에는 이미 `gc.conf`·`memory-swap.conf`·`pipeline.conf`가 있다. `gc.conf`가 `ExecStart=`를 비운 뒤 G1 줄로 다시 정한다([0단계 운영 읽기 197~200줄](../00-baseline/raw/prod/2026-12-02-prod-readonly.txt), [ADR 0040](../../adr/0040-prod-heap-cap-144m.md)).
- systemd는 drop-in을 파일 이름의 사전 순서로 적용한다. 예를 들어 `20-jvm-flags.conf`는 `gc.conf`보다 앞이라, 나중에 읽힌 `gc.conf`가 `ExecStart`를 다시 G1 줄로 되돌린다. 오류 없이 `MALLOC_ARENA_MAX=2`만 들어가고 SerialGC·C1만은 빠진다.
- `gc.conf`보다 뒤에 오는 이름(예: `zz-jvm-flags.conf`)도 동작은 하지만, `ExecStart`를 정하는 파일이 둘이 되어 헷갈린다. ADR 0040이 `-Xmx`를 바꿀 때처럼 `gc.conf` 한 파일만 고친다.

반영 절차(사용자 결정 뒤에만):
1. 원본을 drop-in 폴더 **밖**에 백업한다(`.conf`로 끝나는 파일을 폴더 안에 두면 systemd가 같이 읽는다).
   `sudo cp /etc/systemd/system/trova-backend.service.d/gc.conf /opt/trova-backend/gc.conf.bak-g1-144m`
2. `gc.conf`를 아래 내용으로 바꾼다. 폴더는 root만 쓸 수 있으므로 `sudo ... > gc.conf` 리다이렉션이 아니라 `sudo tee /etc/systemd/system/trova-backend.service.d/gc.conf`에 내용을 넣어 쓴다(또는 내용을 홈 폴더 파일로 만든 뒤 `sudo cp`).

```
# /etc/systemd/system/trova-backend.service.d/gc.conf
[Service]
Environment=MALLOC_ARENA_MAX=2
ExecStart=
ExecStart=/usr/bin/java -Xmx144m -Xss256k -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:ReservedCodeCacheSize=80m -XX:MaxMetaspaceSize=256m -XX:TieredStopAtLevel=1 -Xlog:gc*=info,gc+cpu=info,safepoint=info:file=/opt/trova-backend/gc-logs/gc.log:time,uptime,level,tags:filecount=5,filesize=10m -jar /opt/trova-backend/app.jar
```

3. `sudo systemctl daemon-reload && sudo systemctl restart trova-backend`

**반영 뒤 확인**(하나라도 다르면 바로 되돌린다):
1. `ExecStart`를 정하는 drop-in이 `gc.conf` 하나뿐인지: `grep -l ExecStart /etc/systemd/system/trova-backend.service.d/*.conf` → `gc.conf`만 나와야 한다.
2. 합쳐진 설정: `systemctl cat trova-backend`의 마지막 `ExecStart=` 줄과 `systemctl show trova-backend -p ExecStart`에 `-XX:+UseSerialGC`·`-XX:TieredStopAtLevel=1`이 있고 `-XX:+UseG1GC`가 없다.
3. 실제 프로세스: `systemctl show -p MainPID --value trova-backend`로 PID를 얻고,
   - `tr '\0' ' ' < /proc/<PID>/cmdline`에 `-XX:+UseSerialGC`·`-XX:TieredStopAtLevel=1`이 있다.
   - `sudo -u trova jcmd <PID> VM.flags`에 `-XX:+UseSerialGC`·`-XX:TieredStopAtLevel=1`·`-XX:ReservedCodeCacheSize=83886080`이 있고 `UseG1GC`가 없다.
   - `sudo cat /proc/<PID>/environ | tr '\0' '\n' | grep MALLOC_ARENA_MAX` → `MALLOC_ARENA_MAX=2`. (`environ`은 `trova`만 읽을 수 있어서 `sudo tr ... < /proc/<PID>/environ`처럼 리다이렉션으로 읽으면 SSH 사용자의 셸이 파일을 열어 `Permission denied`가 난다. `sudo cat`이 직접 읽게 한다. `EnvironmentFile`의 `.env`가 같은 이름을 정하면 그 값이 이긴다. 1단계 운영 읽기에서 `MALLOC_*`는 없었다.)
4. `/actuator/health`가 UP인지 본다. java RSS(`ps -o rss= -p <PID>`)는 재시작 직후 값이 아니라 반영 전 값(521MiB, 가동 21시간 32분)과 비슷한 가동 시간(예: 하루 뒤)에 다시 읽어 비교해 남긴다.

**되돌리기**:
1. `sudo cp /opt/trova-backend/gc.conf.bak-g1-144m /etc/systemd/system/trova-backend.service.d/gc.conf`
2. `sudo systemctl daemon-reload && sudo systemctl restart trova-backend`
3. 위 확인 2·3을 다시 해서 `-XX:+UseG1GC`가 돌아오고 `UseSerialGC`·`TieredStopAtLevel`·`MALLOC_ARENA_MAX`가 없어졌는지 본다. `MALLOC_ARENA_MAX`는 `sudo cat` 명령이 오류 없이 끝났고(`Permission denied` 등이 없고) 출력이 비었을 때만 없어진 것으로 본다. `/actuator/health` UP을 확인한다.

**왜 조건부인가 — 처음 정한 판정 기준을 다 지키지는 못했다.**
- **기준을 지킨 것**
  - RSS가 c1보다 67MiB 줄었고, 2회 모두 같은 방향이었다(441·444 대 511·507).
  - 오류: 5xx는 0건으로 같았다. 응답 없음은 10명에서 비슷했다(c1 25·22, c5 26·24).
- **나빠지지 않았지만 개선 근거로도 쓰지 않는 것**
  - 25명 응답 없음은 c1 144·81, c5 53·79건이었다. c1은 25명에서, c5는 50명에서 멈췄다.
  - 하지만 멈춘 단계 차이는 20% 경계값 차이(c1 2회차 20.7% 대 c5 2회차 18.7%)이고, 같은 c1 안의 회차 차이(42% 대 21%)가 더 크다. 그래서 버티는 사용자 수가 늘었다고 보지 않는다.
- **기준을 못 지킨 것**
  - **GC 최대 멈춤이 늘었다.** G1은 동시 표시를 다른 스레드에서 하지만, SerialGC는 모든 정리를 멈춘 채로 한다.
  - 0.125 CPU 부하 중 최대 멈춤은 c1 5.6~10.9초, c5 14.1~29.0초, c4 5.9~36.8초였다.
  - 운영은 2 vCPU이고 7일 GC 최대가 1.49초(0단계)여서, 운영 차이는 이보다 훨씬 작을 것으로 본다(추정).
- **C1만 쓰는 것의 위험**: 오래 돌면 최고 최적화(C2)가 없어 CPU당 처리량이 떨어질 수 있다.
  - 이번 측정은 단계당 2분이라 이 차이를 보지 못했다. CPU 평균은 모든 설정이 상한(12.5%)에 붙어 있었다.
- 그래서 **운영 반영은 사용자 결정 뒤에 한다.**
  - 반영하면 이틀 동안 운영 GC 최대 멈춤(Grafana)과 p95를 전과 비교한다.
  - GC 최대 멈춤이 2초를 넘거나 p95가 나빠지면 되돌린다.
  - 더 안전한 대안은 아래 "다음에 볼 것"에 있다.

### 탈락·보류한 설정과 이유

| 설정 | 이유 |
|---|---|
| c2 `MALLOC_ARENA_MAX=2` 단독 | 운영과 같은 THP 조건에서는 −6~−12MiB에 그쳤다. 0단계 −140MiB는 THP `always`가 부풀린 값이었다. 넣어도 손해는 없어 추천 줄에는 남겼다 |
| c3 + SerialGC | NMT 밖이 늘어 RSS가 c2와 같다(490 / 487). 단독 효과 없음 |
| c4 + 코드 캐시·메타스페이스 상한 | RSS −23MiB인데 GC 최대 멈춤이 36.8초까지 늘었다. c5가 메모리를 더 줄이므로 c4만 쓸 이유가 없다 |
| AppCDS | 운영에서 CDS 아카이브를 만들다 VM이 멈춘 장애(2026-11-13, 학습 중 RSS 735MB)가 있어 후보에서 뺐다. 대신 `TieredStopAtLevel=1`(c5)을 쟀다 |
| THP 설정 변경(후보 6) | 운영이 이미 `madvise`이고 java의 AnonHugePages가 0kB다. 1단계에서 할 일이 없어 4단계(OS 정리)로 넘긴다 |

## 운영 기대 효과 (추정)

- 복제 c5 − c1 = **−67MiB**(509 → 442). 이 중 −63MiB는 JVM 안(NMT), −4MiB는 밖이다.
- 복제 RSS에는 NMT 자체 비용이 들어 있고 운영에는 없다. 두 설정 모두에 들어가는 몫이라 이 차이에는 영향이 작다고 본다.
- 운영에서도 줄 몫:
  - G1 자료구조: 힙 144MiB면 운영도 약 40MiB다.
  - 코드 캐시: 운영 58~59MiB인데 C1만 쓰면 줄어든다.
  - 프로파일 메타데이터: 클래스·메타 −12MiB.
- 그래서 **운영 java RSS 521MiB(533,524kB) → 약 455~470MiB(−50~−65MiB)**로 추정한다.
- 운영 서버 여유(MemAvailable 127MiB, 2026-12-02 10:18 UTC 읽기) 기준으로는 **메모리 여유(MemAvailable)가 약 40~50% 늘어나는 셈**이다(추정). 동시 사용자 수(용량)가 그만큼 는다는 뜻이 아니다. 복제에서 버티는 사용자 수는 거의 바뀌지 않았다.
- 아레나 몫은 운영 THP가 `madvise`라 복제와 같이 몇 MiB 수준일 것으로 본다. 0단계에서 추정한 25~50MiB보다 작다.
- 운영에 넣은 뒤 RSS를 실제로 읽어 이 추정을 바로잡는다.

## 운영 읽기 (읽기만, 2026-12-02 10:18 UTC)

[raw/prod/2026-12-02-prod-thp-java.txt](raw/prod/2026-12-02-prod-thp-java.txt)

- THP `always [madvise] never`, defrag `madvise`
- java AnonHugePages 0kB
- Temurin 21.0.12+8, 커널 6.8.0
- java RSS 533,524kB(521MiB, 가동 21시간 32분), 스레드 87개
- MemAvailable 130,296kB, glibc 2.35, `MALLOC_*` 환경 변수 없음
- 운영 설정 변경·재시작·부하는 하지 않았다.

## 복제를 운영 THP와 같게 만든 방법

- 복제 Docker VM은 THP `always`, 운영은 `madvise`다. 0단계는 이 차이 때문에 아레나 효과가 부풀려졌다.
- VM 설정은 바꾸지 않았다. 컨테이너 안에서 [thp_off_exec.py](reproduce/thp_off_exec.py)가 java에만 THP를 끈다.
  - `prctl(PR_SET_THP_DISABLE)`을 건 뒤 java로 `exec`한다. 이 설정은 exec와 자식 프로세스에 이어진다.
- 모든 회차의 스냅숏에서 java AnonHugePages가 0kB임을 확인했다(summary.md의 AnonHuge 열).

## 부하 — 진짜 사용자처럼 (근거와 약점)

단위는 VU가 아니라 **동시 접속 사용자 수**다. 사용자 한 명의 세션은 [flow.js](reproduce/flow.js)에 있다.

1. 앱을 열면 홈 API 8개를 동시에 부른다(사용자·동의·알림·북마크·여행·초안·장소·진행 목록).
2. 3~15초 생각한다.
3. 85% 확률로 여행 상세를 연다(5개 동시 요청).
4. 장소 1~3곳을 본다. 상세와 사진을 동시에 부르고(사진은 앱과 같은 10초 시간 초과), 30%는 메모를 수정하고 10%는 순서를 바꾼다.
5. 여행이 2일 이상이면 20%는 다른 날의 빈 시간 추천을 본다. 15%는 대안을 찾는다. 5%는 영상을 공유한 뒤 진행 목록을 5초 간격으로 3번 확인한다.
6. 5~20초 뒤 다시 앱을 연다.

- 위 세션과 별도로, 사용자 수 × 0.6(반올림)만큼의 SSE 연결(`/api/trips/{id}/events`)이 20~90초씩 유지했다가 3~15초 뒤 다시 연결한다. 여행 화면을 열었는지와 상관없이 단계 내내 연결한다(`flow.js`의 `sse` 시나리오).
- 사용자는 단계 시작 뒤 0~30초 사이에 흩어서 들어온다.
- 사용자마다 자기 여행이 있다. 일수 1~3일, 하루 장소 3~6곳이고, [seed.sql](reproduce/seed.sql)이 사용자 300명 몫을 만든다.

| 근거 | 쓴 곳 | 약점 |
|---|---|---|
| 앱 화면 코드(앱 레포 main f7addea): HomeScreen, MainTabs 5초 폴링, useTripDetailState, tripStream, usePlacePhotos | **주 근거**: 화면 순서와 화면마다 동시에 부르는 API | 화면을 어떤 순서·빈도로 쓰는지는 코드로 알 수 없다 |
| PostHog 30일([usage-mix.json](raw/prod/usage-mix.json)) | 보조: 대안 열기·검색이 가장 많음 → 대안 15% | **사용자 3명, 하루, 이벤트 26건**뿐이다. 비율 근거로는 매우 약하다 |
| 운영 Grafana 7일 uri별 요청 수 | 쓰지 않음 | 53.7만 건 중 52.5만 건이 7개 시간대에 몰린 부하 시험 요청이다. 시간당 요청 중앙값은 0이다 |
| 생각 시간·세션 간격·장소 수·기능 비율 | 추정 | 실측 근거가 없다 |

**0단계 부하와 다른 점**:
- 0단계는 VU마다 "요청 → 1초 쉼"을 반복했다. 비율은 여행 상세 40%·사진 12%·영상 공유 3% 등이었다.
  - light는 조회·메모만이었고, full은 사진·공유를 섞었다.
- 1단계는 생각 시간이 있는 사용자 세션이고, 한 화면의 요청을 동시에 보낸다.
- 그래서 사용자 10명은 초당 요청이 약 1.5~2건으로 0단계 10 VU보다 훨씬 적다. 대신 사진이 장소를 볼 때마다 붙는다.
- 0단계 light 10 VU의 p95 2.8초는 사진이 빠진 혼합이다. 이번 숫자와 바로 비교하지 않는다.

## 측정 도구 수정 (첫 실행 → 두 번째 실행)

| 문제 | 첫 실행에서 일어난 일 | 고친 것 (2e5a2a7) |
|---|---|---|
| **요청 수 집계 버그** | 요청 수를 k6 Trend의 `count`에서 읽었는데, Trend 요약에 `count`를 넣지 않아 항상 0이었다. 그래서 오류 비율이 1.0으로 계산돼 **모든 회차가 10명에서 "100%"로 잘못 멈췄다**. 실제 비율은 7~24%로, c1 2회차만 20%를 넘었다(회차별 값은 [첫 실행 README](raw/replica-attempts/1-20261202-1930/README.md)) | 결과 종류별 Counter의 합으로 센다. 리포트도 같은 방식으로 다시 계산한다 |
| 사진 경로가 데워지지 않음 | 1 CPU 예열에서 사진·장소 상세를 빼서, 그 코드의 JIT 컴파일이 0.125 CPU 첫 단계에서 일어났다 | 1 CPU 예열 뒤 사진 포함 3명·90초를 더 돌린다(판정에 안 씀) |
| 전원 동시 시작 | 10명이 0초에 한꺼번에 앱을 열었다 | 0~30초 사이에 흩어서 들어온다 |

첫 실행 결과는 지우지 않고 [raw/replica-attempts/1-20261202-1930](raw/replica-attempts/1-20261202-1930/)에 남겼다.

## 측정 방법

[reproduce/run_all.sh](reproduce/run_all.sh) 한 파일이 사람 입력 없이 전체를 돈다(두 번째 실행 99분).
다시 돌리면 커밋된 `raw/replica`를 `raw/replica-attempts/<시각>`으로 옮기고 새로 쓴다(지우지는 않는다). 커밋된 결과와 비교하려면 돌리기 전에 브랜치를 따로 만든다.

각 회차의 순서([run_jvmflags.py](reproduce/run_jvmflags.py)):
1. 1 CPU로 기동한다.
2. `jcmd VM.flags`로 옵션이 실제로 적용됐는지 확인한다(summary.md의 "플래그 확인" 열).
3. seed를 넣는다.
4. 예열한다: 1 CPU에서 5명·150초 가볍게, 이어서 3명·90초 사진 포함.
5. 0.125 CPU로 내리고 60초 쉰 뒤 스냅숏을 찍는다(RSS, NMT, cgroup, smaps).
6. 단계 부하를 건다: 10 → 25 → 50 → 100명, 단계마다 120초. 80초 지점에서 스냅숏을 찍고, docker stats(5초 간격)와 GC 로그를 함께 남긴다.

- 표와 SVG 차트는 [report_jvmflags.py](reproduce/report_jvmflags.py)가 만든다.
- 가짜 외부 API·Dockerfile·Prometheus 설정은 0단계 것을 그대로 쓴다.
- 복제 측정은 운영 서버·운영 DB·실제 외부 API를 건드리지 않았다.
- 운영은 읽기만 했다: SSH 읽기 명령(THP·java 상태, 명령은 [운영 읽기 파일](raw/prod/2026-12-02-prod-thp-java.txt) 머리에 있음)과 Grafana Cloud·PostHog 읽기 쿼리([prod_usage_mix.py](reproduce/prod_usage_mix.py), 결과 [usage-mix.json](raw/prod/usage-mix.json)).

## 차트

| 파일 | 내용 |
|---|---|
| [img/jvmflags-rss.svg](img/jvmflags-rss.svg) · [png](img/jvmflags-rss.png) | 설정별 예열 뒤 쉼·부하 중 RSS |
| [img/jvmflags-nmt.svg](img/jvmflags-nmt.svg) · [png](img/jvmflags-nmt.png) | 설정별 JVM 영역(NMT)과 NMT 밖 |
| [img/jvmflags-latency.svg](img/jvmflags-latency.svg) · [png](img/jvmflags-latency.png) | 단계별 응답 p95, 5xx + 응답 없음 건수, GC 멈춤 합 |

PNG는 실행 스크립트의 헤드리스 Chrome이 60초 안에 끝나지 않아(3장 모두) 매니저가 따로 만들었다.

## 다음에 볼 것

1. **3단계를 1순위로 올린다.** 사진 API의 동시 처리를 제한하고, 넘치면 사진 없이 또는 503 + `Retry-After`로 빨리 거절한다. 이미지를 힙에 통째로 올리지 않는다(받으면서 줄여 읽기).
   - 이번 결과에서 버티는 사용자 수를 막는 것은 옵션이 아니라 사진 경로였다.
2. 같은 도구로 3단계 뒤 c1·c5를 다시 잰다. 사진 경로의 Humongous·Full GC가 사라지면 SerialGC의 긴 멈춤도 다시 평가한다.
3. 안전한 대안 후보(이번에 안 잰 것): **G1을 유지하고 C1만(`TieredStopAtLevel=1`) + 코드 캐시 상한**을 쓴다.
   - GC 영역 −40MiB는 포기하지만, 코드·메타 −21MiB는 GC 멈춤 위험 없이 얻을 수 있다(추정).

## AI 활용 방식 (사실 그대로)

- **작업자 에이전트(Claude Code, Orca 워커 세션)**가 한 일:
  - 운영 읽기 명령을 실행했다.
  - 앱 코드를 읽어 사용자 흐름을 설계했다.
  - 측정 도구(compose, k6 흐름, 실행·리포트 스크립트, THP 래퍼)를 만들었다.
  - 결과를 분석하고 이 문서를 썼다.
  - 작업자는 docker·파이썬 실행이 막혀 있어 측정을 직접 돌리지 않았다.
- **매니저 에이전트**가 한 일:
  - 도구 커밋을 읽고 검토한 뒤 `run_all.sh`를 실행했다(첫 실행 92분, 두 번째 실행 99분).
  - 첫 실행 결과에서 "10명에서 100% 멈춤"이 이상하다고 짚었다. 작업자가 원인(집계 버그)을 찾아 고쳤고, 매니저가 다시 실행했다.
  - 운영 사용 비율 수집 스크립트도 매니저가 실행했다.
- 다른 세션이 0단계 README를 재검수했다. 지적된 낮음 3건(5xx 건수 구분, 차이 105.1MiB, B-2 제목)을 이 PR에서 고쳤다.

## 못 한 것과 이유

- **p95로 설정 비교**: 모든 단계에서 시간 초과 상한(30초)에 붙어 구분이 안 됐다. 응답 없음 수와 멈춘 단계로 대신했다.
- **50·100명 단계**: c1은 25명, c4·c5는 50명에서 멈춰 100명 숫자가 없다.
- **c2·c3의 부하 숫자**: 첫 실행은 집계 버그로 10명에서 멈췄다. 두 번째 실행은 시간 절약을 위해 c1·c4·c5만 돌았다(매니저 지시). 그래서 c2·c3은 예열 뒤 메모리와 10명 단계 값만 있다.
- **C1만 쓰는 것의 장기 처리량**: 단계당 2분이라 C2 최적화 차이를 보지 못했다.
- **가짜 외부 API의 한계**:
  - Google Places 가짜 응답이 `{}`라서 장소 상세·대안의 실제 처리량은 운영과 다르다.
  - `saved_places`를 seed하지 않아 `GET /api/places`는 빈 목록이다.
  - 대화(conversation) 스트림은 부하에서 뺐다.
  - 이 한계는 모든 설정에 똑같이 적용되므로 설정 사이 비교에는 쓸 수 있다.
- **운영 반영**: 하지 않았다(지시). 운영 기대 효과는 추정이다.

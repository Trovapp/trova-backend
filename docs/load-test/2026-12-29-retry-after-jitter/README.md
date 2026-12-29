# 서버가 바쁠 때 다시 올 시간 흩기: 전후 비교 (#703)

> **상태: 재기 전.** 가설·예상값·판정 기준을 이 커밋으로 고정한다. 결과를 보고 바꾸지 않는다. 결과·원인은 측정 뒤에 아래 4절부터 쓴다.

## 1. 문제

- 입장 상한([ADR 0070](../../adr/0070-api-admission-limit.md))은 넘친 요청을 503 + `Retry-After: 5`로 거절한다. 앱은 그 값만큼 기다렸다 다시 보낸다.
- #698 시험([4.3](../2026-12-29-arrival-pattern/README.md))에서 496건을 100ms에 보내 거절된 363·364건을 **모두 정확히 5초 뒤** 다시 보내면 약 150ms 안에 다시 몰려 64~67%가 또 거절됐다. 5~10초 사이로 흩으면 0건이었다. 그때 흩기는 k6가 스스로 한 것이었다.
- 이번에는 서버가 거절마다 `Retry-After`를 5~10 정수 초 중 무작위로 준다(사용자 결정 D4, 설정 `app.admission.retry-after-jitter-seconds` 기본 5, 0이면 예전처럼 5 고정). k6는 서버가 준 값을 앱처럼 지켜 다시 보낸다(`RETRY=server`: 정수만 읽고 30초를 넘으면 30초).
- 정수 초라 같은 값을 받은 요청은 여전히 같은 초에 함께 다시 온다(약 150ms 폭의 무리 여섯 개). 그 무리가 줄(동시 8 + 대기 100)을 넘는지도 본다.

## 2. 가설과 예상값 (재기 전에 고정)

기호와 조건은 #698과 같다: R = 160(#698 측정값, 고정), N2 = 2 × (R + 8 + 80) = 496건을 100ms에 고르게, 동시 8·대기 100·대기 10초, 처리량 μ ≈ 183건/초(#698 5.4).

| 번호 | 가설 | 예상값 | 틀렸다고 볼 조건 |
|---|---|---|---|
| J1 | 고치기 전(5초 고정)에 서버 값을 지켜 다시 보내면 #698의 "5초 뒤 한꺼번에"와 같다 | 첫 503 약 364~372건, 다시 보낸 것의 재거절 60~70%(#698 64.3·67.2%) | 재거절이 50% 아래 |
| J2 | 고친 뒤(5~10 정수 무작위)에는 다시 보낸 것이 거의 다 성공한다 | 값마다 약 61건(364 ÷ 6)이 약 150ms 안에 온다. 61 < 108이고 다음 무리까지 1초 동안 줄이 빈다(61 ÷ 183 ≈ 0.33초). 재거절 0에 가깝다 | 재거절이 5%를 넘는다 |
| J3 | 정수 초 무리는 줄 안에 들어간다 | 다시 보낸 시각 1초 창 최대 약 61~80건, 100ms 창 최대도 비슷(무리 하나가 한 창에 들어감). 둘 다 108 아래 | 1초 창 최대가 108을 넘는다 |
| J4 | 서버가 고르게 고른다 | 첫 503의 `Retry-After`가 모두 5~10 정수이고 여섯 값이 모두 나오며 값마다 비율 10~25%(기대 16.7%, 364건이면 표준편차 약 2%) | 범위 밖 값이 있거나 비율이 10~25%를 벗어난다 |
| J5 | 바쁘지 않을 때(S1)는 바뀌는 것이 없다 | 고른 도착 초당 80건 30초에서 전후 모두 503·응답 없음 0, p95 차이 max(20ms, 20%) 이하 | 503이 생기거나 p95 차이가 기준을 넘는다 |

## 3. 방법

- 구성은 #698 두 대 그대로다: Windows 노트북에 서버만(T89 구성 A: CPU 2·956MiB·힙 144m, 가짜 외부 API, DB 앞 31ms, seed prod10x), 맥에서 k6 2.2.0(와이파이). 도구는 #698·#702에서 고친 `../2026-12-29-arrival-pattern/split/`를 쓴다.
- 두 JAR: 고치기 전 `797d0409`(main, #704 병합 뒤), 고친 뒤 `74a3d480`(이 PR의 코드 커밋). 소스만 `git archive`로 꺼내 빌드한다. 앱 설정은 둘 다 기본값이고, 차이는 Retry-After 흩기 하나다.
- 서버를 JAR마다 새로 띄운다(전 → 내림 → 뒤). 순서 효과를 줄이려고 각 서버에서 같은 순서로 S1 한 번, N2 100ms `RETRY=server` 3회를 잰다(목표는 각 2회 이상, 하나가 빠져도 2회가 남게 3회).
- 요청마다 받은 `Retry-After`를 k6 `ra` 태그와 CSV `retry_after_s` 열에 남긴다. 재거절 비율 = 다시 보낸 것 중 503 ÷ 다시 보낸 수.
- 두 컴퓨터 모두 프로그램 기록을 남긴다(맥 `mac-procs.log`, 윈도우 `win-procs.log`는 `server.py sampler` 창과 함께 따로 기록). 재기 직전에 매니저에게 다른 세션의 무거운 작업을 멈췄는지 확인받는다.
- S2·S3 서버 쪽 확인(맥 없이, 윈도우에서 `127.0.0.1`로): 고친 JAR를 폭 5와 폭 0(`APP_ADMISSION_RETRY_AFTER_JITTER_SECONDS=0`)으로 띄워 각각 동시에 300건을 보내 받은 503의 `Retry-After`를 센다. 정상은 폭 5에서 5~10 정수로 흩어짐, 폭 0에서 모두 5다. 이것은 전후 비교 숫자로 쓰지 않는다.

### 판정 기준 (재기 전에 고정)

- **M2 목표**: 전후 각 2회 이상 유효 회차의 재거절 비율을 한 표에 적고, 뒤의 평균이 전의 평균보다 낮아야 한다. 추가로 J1(전 50% 이상)·J2(뒤 5% 이하)를 본다.
- **유효 회차**: #698과 같다. 발생기 정상(빠진 반복 0, 보낸 수 = 정한 수, 흔들림 p99 10ms 이하), 호스트 조건(측정 중 남은 메모리 4.5GB 이상, 에뮬레이터 0개), 맥 CPU 80% 넘은 표본이 그 회차에 없음. 벗어나면 빼고 한 번 다시 잰다(`run_mac.sh`가 발생기 밀림은 자동으로 한 번 다시 잰다).
- 같은 컴퓨터에서 다른 무거운 작업이 몰림 ±10초 안에 돈 회차는 빼고 숫자와 까닭을 남긴다.
- 결과가 예상과 다르다는 이유로는 빼지 않는다. 회차 값을 모두 적고 좋은 쪽만 고르지 않는다.

### 재는 명령과 순서

Windows(서버, 레포 폴더):

```powershell
$A = "docs/load-test/2026-12-29-arrival-pattern/split"
python $A/server.py build --ref 797d0409 --save-as before
python $A/server.py build --ref 74a3d480 --save-as after
# 1) 고치기 전
python $A/server.py up --jar before --out docs/load-test/2026-12-29-retry-after-jitter/raw/before/server
python $A/server.py sampler        # 다른 창, 맥이 끝나면 Ctrl+C
#    맥: run_mac.sh --only-retry-server --rate 160 --tag before --passes 3
python $A/server.py down
# 2) 고친 뒤
python $A/server.py up --jar after --out docs/load-test/2026-12-29-retry-after-jitter/raw/after/server
python $A/server.py sampler
#    맥: run_mac.sh --only-retry-server --rate 160 --tag after --passes 3
python $A/server.py down
python $A/server.py report --server docs/load-test/2026-12-29-retry-after-jitter/raw/before/server --mac <맥 before 폴더>
python $A/server.py report --server docs/load-test/2026-12-29-retry-after-jitter/raw/after/server --mac <맥 after 폴더>
```

맥(부하, 레포 폴더, 이 PR 브랜치):

```bash
bash docs/load-test/2026-12-29-arrival-pattern/split/run_mac.sh --base http://<Windows 주소>:18080 --only-retry-server --rate 160 --tag before --passes 3
bash docs/load-test/2026-12-29-arrival-pattern/split/run_mac.sh --base http://<Windows 주소>:18080 --only-retry-server --rate 160 --tag after --passes 3
```

한 번에 약 health 20초 + S1 30초 + 쉼 20초 + (몰림 회차 약 75초 + 쉼 20초) × 3 ≈ 6분.

## 4. 결과

(측정 뒤에 쓴다)

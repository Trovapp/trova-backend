# 다시 재기 (T89 분리 부하 시험)

서버는 이 Windows 노트북(Docker Desktop, WSL2), 부하는 맥(k6)이다. 같은 공유기 안에서 맥이 Windows의 앱 포트 하나(18080)로 접속한다.
PRD는 [../PRD.md](../PRD.md), 기계 사양과 정한 구성 크기는 [../README.md](../README.md).

## 파일

| 파일 | 하는 일 |
|---|---|
| `compose.yml` | 앱(main JAR + 분석 파이썬) · Postgres 17(pgvector, `pg_stat_statements`) · toxiproxy(DB 앞 지연) · Kafka · 관문(gate) · 가짜 외부 API(mock) · postgres-exporter · Prometheus |
| `configs/a.env`, `configs/b.env` | 구성 A(CPU 2, 956MiB, 힙 144m) · B(CPU 8, 8GiB, 힙 1g). 이 파일 하나로 크기를 바꾼다 |
| `configs/external-real.env`, `configs/external-fake.env` | 실제 외부 API(기본) · 가짜 외부 API(T88 `fake_external.py`·`fake_pipeline.py`) 스위치 |
| `harness.py` | Windows: 빌드, 띄우기(인증서·seed·meta.json), DB 지연 켜고 끄기, 노트북 안 확인 실행, 상태, 내리기 |
| `sampler.py` | Windows: 2초마다 컨테이너 CPU·메모리, 힙·GC, Hikari, Postgres 연결·`pg_stat_statements` 상위 쿼리, 관문 누적, 입장 제한·칸 거절, 경로별 요청당 SQL 수를 `server-samples.jsonl`로 |
| `report.py` | 서버 기록을 맥 단계 시각으로 나눠 단계별 표(앱 CPU·힙·GC·Hikari·DB·상위 쿼리·DB 시간 비율 추정)를 만든다 |
| `egress_gate.py` | real 모드 관문: Gemini·Google·카카오 호출을 세고 실제 서버로 보낸다. Gemini 429 한 건이면 Gemini 정지, Google은 상한까지만 |
| `seed.sql` | 합성 데이터(크기는 psql 변수). 사진·요약이 이미 저장된 장소를 여행이 돌려 써서 조회는 외부 API를 부르지 않는다(T91과 같은 조건) |
| `make_tokens.py` | 시험 앱 전용 JWT(맥·Windows 어디서나). 비밀값은 격리용이며 운영 값이 아니다 |
| `k6/run_mac.sh` | 맥: 기본 지연(health 100회), 맥 CPU 기록, S1~S4 실행 |
| `k6/s2_crowd.js`, `k6/s3_analysis.js` | S2 몰림, S3 동시 분석. S1은 T91 `flow.js`를 그대로 쓴다 |
| `test_reproduce.py` | Docker 없이 도는 확인(`python -m unittest test_reproduce`). 메트릭 설정은 앱 JAR의 Spring으로 묶어 본다 |
| `MetricsBindingCheck.java` | 위 확인이 쓰는 작은 Java 파일(앱 코드 아님, JAR 안 Spring Boot 라이브러리로 실행) |

## 앱 설정에서 운영과 다른 것

- 운영 JVM 옵션은 그대로다(`-Xss256k -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:ReservedCodeCacheSize=80m -XX:MaxMetaspaceSize=256m -XX:TieredStopAtLevel=1`, `MALLOC_ARENA_MAX=2`, 운영과 같은 GC 로그). `-Xmx`만 구성마다(A 144m, B 1g).
- THP: WSL2 커널 기본(always)이 운영(madvise)과 달라 T55 래퍼(`03-heavy-limits/reproduce/thp_off_exec.py`)로 java 프로세스만 끈다.
- 사용자 보호 한도(IP 분당 한도, 주간 공유 한도, 하루 장소 호출, 사진 하루 한도)는 크게 푼다. 부하 발생기 IP가 하나이고 테스트 계정이 많은 사용자를 대신하기 때문이다. 입장 제한·무거운 일 제한 등 나머지는 운영 기본값이다.
- `AUTO_DRAFT_ENABLED` 기본 false(운영은 켜짐, 분석 1건당 Gemini 1회 더). `APP_PHOTOS_GOOGLE_MONTHLY_CAP` 기본 0(앱은 로컬 DB로 세서 운영 사용량을 모른다).
- Hikari 획득·사용 시간 분포는 `SPRING_APPLICATION_JSON`으로만 켠다(`management.metrics.distribution.percentiles-histogram[hikaricp.connections.acquire]`, `[...usage]` = true). 사용 중·대기 중·최대는 원래 나온다. 앱 코드는 바꾸지 않았다.
  - 환경 변수 이름(`MANAGEMENT_METRICS_DISTRIBUTION_PERCENTILES_HISTOGRAM_HIKARICP_*`)으로 넣으면 안 된다. Spring이 `percentiles.histogram...`으로 읽어 `percentiles`(double[])에 묶으려다 앱이 뜨지 않는다(2026-12-15 매니저 실행에서 확인).
  - `test_reproduce.py`가 앱 JAR 안 Spring Boot 바인더(`MetricsBindingCheck.java`)로 compose 값이 묶이는지, 예전 이름은 실패하는지 확인한다. java와 빌드된 JAR가 없으면 이 두 확인은 건너뛴다.
- 풀 크기는 운영과 같은 Hikari 기본(10)이다. 운영도 기본 10이다(#594 풀 조정 측정은 설정 변경 없음, 레포 설정에도 값 없음. 2026-12-15 매니저 확인).
- DB는 운영에서 서버 밖(Supabase)이라 앱 상한과 따로 A·B 모두 CPU 2, 2GiB로 고정했다. Kafka도 운영처럼(Aiven) 앱 상한 밖이다.

## Windows: 서버

PowerShell에서 레포 폴더 기준. 시작 전 PRD 3절 정리(에뮬레이터·맞테스트 자동화 멈춤, 충전기, 고성능 모드)를 하고 Docker Desktop을 켠다.

```powershell
$R = "docs/load-test/2026-12-split-machine/reproduce"
python $R/harness.py build                                   # JAR + 앱 이미지(처음 한 번, 코드가 바뀌면 다시)
# 실제 외부 API(기본): reproduce/secrets.env 필요(secrets.env.example 복사, 세 이름만). Google 상한은 이번 달 남은 무료 양 안
python $R/harness.py up --config a --external real --google-cap 300
# 같은 조건 반복용 가짜 외부 API
python $R/harness.py up --config b --external fake
# 운영 Supabase 왕복(31.5ms, 2026-11-04 실측, ADR 0036)을 넣는 회차: up --db-latency-ms 31, 또는 떠 있는 채로
python $R/harness.py latency on --ms 31
python $R/harness.py latency off
python $R/harness.py check                                   # 노트북 안에서 1명 120초(분석 0, 대안 찾기 0)
python $R/sampler.py                                         # 다른 창에서. Ctrl+C로 멈춤
python $R/harness.py status
python $R/harness.py down
```

- DB 지연 스위치(T93에서 고침). T92까지는 toxiproxy가 internal 망(backend)에만 붙어 Docker가 19385를 호스트에 열지 않았고,
  `up --db-latency-ms`·`latency on`이 "toxiproxy 지연 추가 실패(0)"로 멈췄다. 지금은 toxiproxy를 `pub` 망에도 붙여 포트가 열리고,
  그래도 닿지 않으면 harness가 컨테이너 안 `/toxiproxy-cli`로 같은 지연을 넣는다(화면에 "toxiproxy-cli로 바꾼다"가 찍힌다).
  떠 있는 채 바꾼 지연은 마지막 `up`의 `meta.json`(`db_latency_ms`, `toxics`, `latency_changes`)에 남는다. 처음 한 번 확인:

  ```powershell
  python $R/harness.py down
  python $R/harness.py up --config a --external fake --bind-ip 127.0.0.1 --db-latency-ms 31   # "DB 지연 31ms"까지 멈추지 않고 진행
  Invoke-RestMethod http://127.0.0.1:19385/proxies/pg/toxics                                  # latency 31 한 개(포트가 열렸는지)
  python $R/harness.py latency off; python $R/harness.py latency on --ms 31                   # 둘 다 JSON을 찍고 끝남
  Get-Content -Encoding utf8 <결과 폴더>/meta.json | Select-String db_latency_ms,latency_changes  # 31과 바꾼 기록
  docker exec trova-t89-toxiproxy-1 /toxiproxy-cli inspect pg                                   # 뒷길 확인(같은 지연이 보임)
  ```

- 구성을 바꿀 때는 `down` 뒤 `up --config b`. 한 비교(전·후)는 같은 구성·같은 기계·같은 Docker 설정에서만 한다(PRD 4절). `meta.json`에 `.wslconfig`·Docker 자원·JAR 해시·yt-dlp 버전이 남는다.
- Google 상한 300의 근거: 2026-12 이번 달 운영 사용량이 근처 검색(대안 찾기) 551건, 텍스트 검색 11건, 상세 11건이다. 근처 검색 Enterprise 무료 월 1,000건 중 남은 449건에서 이번 시험 상한을 300으로 잡았다(매니저 확인). 달이 바뀌거나 사용량이 바뀌면 다시 정한다.
- Google 1건 확인(다음 실제 API 회차 전에 한 번). T90에서 Google 근처 검색 300건이 모두 400이었다. 원인은 관문이었다: 앱(JDK HttpClient + RestClient)은
  POST 본문을 `Transfer-Encoding: chunked`로 보내는데 관문이 `Content-Length`만 읽어 빈 본문을 Google로 넘겼다(T83 관문은 chunked를 읽었고 T89에서 다시 쓰며 빠졌다).
  관문을 고친 뒤 1건만 보내 본다. 상한을 1로 띄우면 실수로 더 나가지 않는다.

  ```powershell
  python $R/harness.py up --config a --external real --google-cap 1
  python $R/make_tokens.py --users 1 --out $env:LOCALAPPDATA/trova-t89/one.json     # 레포 밖. 토큰은 출력하지 않는다
  $T = (Get-Content -Encoding utf8 $env:LOCALAPPDATA/trova-t89/one.json | ConvertFrom-Json)[0].token
  # 몰림 여행(meta.json의 crowd_trip_id, prod10x는 751, 주인 사용자 1)의 빈 시간 추천: 빈 시간마다 Google 근처 검색 1번
  Invoke-RestMethod http://127.0.0.1:18080/api/trips/751/days/1/gap-recommendations -Headers @{Authorization = "Bearer $T"} | Out-Null
  Get-Content -Encoding utf8 -Tail 3 <결과 폴더>/gate/requests.jsonl                  # places.googleapis.com 줄의 status 200, req_bytes 0보다 큼
  python $R/harness.py status                                                          # google 1, status에 google:200
  ```

  - 200이면 고쳐진 것이다. 그래도 400이면 응답 본문의 `error.message`만 읽는다(키를 출력하지 않는다). `API key not valid`나 `referer`·`IP` 제한 문구면 키 제한 문제이므로 매니저에게 알린다.
  - 확인한 1건도 이번 달 무료 양에서 뺀다(상한 300 계산은 아래). T90의 400 300건이 과금됐는지는 확인하지 못했다(Cloud 콘솔에서 사람이 본다).
- 단계별 표: `python $R/report.py --server <결과 폴더> --mac <맥 결과 폴더> ... --out <결과 폴더>/report.md`. 맥 summary.txt의 단계 시각으로 서버 기록을 나눈다.
  계산 방법(DB 시간 비율 하한·상한 등)은 report.py 맨 위 설명에 있다. 큰 기록(`server-samples.jsonl`, `evidence/gc.log`)은 `gzip -9 -c`로 압축본만 커밋하고, report.py는 원본이 없으면 `.gz`를 읽는다.
- seed 크기: `up`의 기본은 `--seed prod10x`(운영 행 수의 10배). 예전 T88 규모는 `--seed t88`. 값 하나만 바꿀 때는 `--users N` 같은 인수가 프리셋을 덮어쓴다. 사용자 수를 바꾸면 맥 `run_mac.sh --users`도 같이 준다(기본 750).

  운영 행 수는 2026-12-15 `pg_stat_user_tables`의 `n_live_tup`(매니저 확인)이다. seed 모양(사용자마다 여행 1개·일정 3일·장소 12곳, 몰림 여행에 모든 사용자)이 고정이라 몇 표는 10배와 조금 다르다.

  | 표 | 운영 | 10배 목표 | prod10x가 만드는 행 |
  |---|---:|---:|---:|
  | users | 75 | 750 | 750 |
  | trips | 131 | 1,310 | 1,310(사용자 여행 750 + 몰림 1 + 추가 559) |
  | trip_members | 132 | 1,320 | 2,059(몰림 여행에 750명이 들어가서 많다) |
  | itineraries | 338 | 3,380 | 3,369 |
  | trip_places | 1,341 | 13,410 | 13,476 |
  | places | 2,624 | 26,240 | 26,240(캐시 장소 60 + 그 밖의 장소 26,180) |
  | place_photos | 30 | 300 | 300(캐시 장소 60 × 5) |
  | saved_places | 3,105 | 31,050 | 30,750(사용자마다 41) |
  | processing_jobs | 617 | 6,170 | 6,170(사용자마다 1 + 추가 5,420) |
  | bookmarks | 512 | 5,120 | 5,250(사용자마다 7) |
  | bookmark_folders | 106 | 1,060 | 750(사용자마다 1) |
- 결과: `docs/load-test/2026-12-split-machine/raw/<시각>-<구성>-<외부>/`(meta.json, seed-output.txt, evidence/gc.log, gate/requests.jsonl, server-samples.jsonl, pg-queries.jsonl, k6-check-u1.*). 인증서는 레포 밖 `%LOCALAPPDATA%/trova-t89/`.
- seed-output.txt 등 harness가 쓰는 글 파일은 모두 UTF-8이다(psql 출력도 UTF-8로 받아 그대로 쓴다). Windows PowerShell 5.1의 `Get-Content`는 코드페이지로 읽어 한글이 깨져 보이므로 `Get-Content -Encoding utf8 <파일>`로 연다.
- seed 열 검사: `test_reproduce.py`의 `SeedSchemaTest`가 `src/main/java/.../entity`를 읽어 표마다 NOT NULL 열(`nullable = false`, 기본형 필드, 생성되지 않는 `@Id`, `@ElementCollection`의 조인 열·`@OrderColumn`·임베더블 필드)을 모으고, seed.sql의 모든 INSERT가 그 열을 채우는지 본다. 한계: 필드 위 어노테이션과 한 줄 필드 선언만 읽는다. `@MappedSuperclass`·`@Embedded`·상속, DB 기본값·CHECK·외래 키 대상 존재, 엔티티 밖 DDL은 보지 않는다. 모르는 열 검사는 표를 가리지 않고 엔티티 전체 열 이름과 비교한다. 그래서 통과해도 실제 seed는 Docker에서 한 번 돌려 봐야 한다.
- 샘플러 단계 이름: 결과 폴더의 `stage.txt`를 고치면 다음 줄부터 바뀐다(맥 단계와 맞추기용).
- 지표 화면: Prometheus `http://127.0.0.1:19390`(이 노트북에서만). 예: `hikaricp_connections_pending`, `rate(hikaricp_connections_acquire_seconds_sum[30s]) / rate(hikaricp_connections_acquire_seconds_count[30s])`, `rate(jvm_gc_pause_seconds_sum[30s])`.
- 쿼리 실행 계획: `docker exec -it trova-t89-db-1 psql -U loadtest -d loadtest` 안에서 `EXPLAIN (ANALYZE, BUFFERS) ...`.

### 맥 접속용 방화벽(시험 동안만, 관리자 PowerShell)

규칙 추가·삭제는 시스템 권한이라 작업자가 직접 하지 않는다. 사람이 관리자 PowerShell에서 한다. 원격 주소를 맥 IP 하나로 좁힌다.

```powershell
# 추가(맥 IP 172.30.1.56, 2026-12-15 매니저 확인)
New-NetFirewallRule -DisplayName "trova-t89-k6" -Direction Inbound -Protocol TCP -LocalPort 18080 -RemoteAddress 172.30.1.56 -Action Allow -Profile Private
# 확인
Get-NetFirewallRule -DisplayName "trova-t89-k6" | Get-NetFirewallPortFilter
# 시험이 끝나면 삭제(PRD 10절)
Remove-NetFirewallRule -DisplayName "trova-t89-k6"
```

- Wi-Fi 네트워크 프로필이 공용(Public)이면 `-Profile Private` 규칙이 적용되지 않는다. 프로필을 확인하고(`Get-NetConnectionProfile`) 맞춘다.
- Docker Desktop(WSL2)의 포트 공개는 Windows 쪽에서 받으므로 위 규칙 하나로 된다. 접속이 안 되면 맥에서 `curl http://<Windows IP>:18080/actuator/health`로 먼저 본다.

## 맥: 부하

```bash
cd <레포>/docs/load-test/2026-12-split-machine/reproduce/k6
BASE=http://<Windows IP>:18080
bash run_mac.sh --base $BASE --scenario s3                     # 순서는 S3부터(PRD 5절)
bash run_mac.sh --base $BASE --scenario s1 --stages 10,30,50,75,100,150,200
bash run_mac.sh --base $BASE --scenario s2 --stages 20,50,100
bash run_mac.sh --base $BASE --scenario s4
```

- 맥 CPU: `top`을 2초마다 `mac-cpu.log`에 남기고 끝에 80% 넘은 표본 수를 `summary.txt`에 적는다. 넘은 구간 결과는 믿지 않는다.
- 기본 지연: 시작할 때 curl로 `/actuator/health`를 100회(0.2초 간격) 불러 `time_connect`·`time_total`의 p50·p95·최대를 `latency.txt`에 남긴다(원본은 `latency-raw.txt`). Windows 방화벽이 ICMP를 막아 ping은 100% 손실이므로 `ping.txt`는 참고용이고, ping이 실패해도 계속한다.
- 사용자 번호: S1·S2는 1번부터, S3는 `--offset 280` 다음부터(흐름 사용자와 겹치지 않게). seed 사용자 수를 바꾸면 `--users`도 같이 준다.
- 맥에 레포 전체가 아니라 묶음(tar)만 옮길 때는 이 폴더와 함께 `docs/memory-diet/07-memory-aware-limits/reproduce/urls.txt`(S3 영상 목록)와
  `docs/load-test/2026-12-15-prod-capacity/reproduce/flow.js`(S1)를 같은 상대 경로로 넣는다. run_mac.sh가 이 파일 기준 상대 경로로 찾는다.
  맥 tar의 `._*` 파일은 Windows에서 풀면 생기는 부산물이니 지우고 커밋하지 않는다.
- run_mac.sh 안 한글 바로 앞 변수는 `${start}부터`처럼 중괄호로 감싼다. 맥 bash가 `$start부터`의 한글까지 이름으로 읽어 `set -u`에서 멈췄다(T90 S3).
  `test_reproduce.py`의 `ShellScriptTest`가 모든 .sh를 검사한다.
- S3 영상: 기본 T83 목록(`docs/memory-diet/07-memory-aware-limits/reproduce/urls.txt`). 회차마다 `--url-start`를 바꿔 같은 영상의 7일 재사용(ADR 0067)을 피한다. `reused=`가 0이 아니면 그 회차는 분석을 안 한 것이다.
- Gemini 429: 서버 관문이 Gemini를 멈추고, 맥 쪽은 `ai_quota=`가 1 이상이면 다음 회차를 멈춘다. 분석 부하는 다음 초기화(KST 17시) 뒤에 이어 간다(PRD 11절). 관문 정지 풀기는 Windows에서 사람이 판단한 뒤 `Invoke-RestMethod -Method Post http://127.0.0.1:19383/resume-gemini`.
- Google 상한: 대안 찾기가 Google 근처 검색을 부른다. 관문 상한에 닿으면(`harness.py status`의 `google_cap_reached`) 대안 찾기 비율을 `--alt-ratio 0`으로 바꾸고 결과에 적는다.

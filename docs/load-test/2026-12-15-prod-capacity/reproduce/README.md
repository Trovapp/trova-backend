# 다시 재기 (T91)

필요한 것: 맥에 k6, psql(Homebrew libpq), 운영 서버 ssh 키, 운영 DB 환경 파일(레포 밖). 비밀 값은 출력하지 않는다.

```bash
D=docs/load-test/2026-12-15-prod-capacity
# 0. 시작 전 확인(읽기 전용): 남은 테스트 계정, 진행 중 작업 0, 사진·요약이 저장된 장소 수, 오늘 Gemini·이달 Google 호출
python3 $D/reproduce/run_prod_capacity.py precheck --env-file <운영 DB 환경 파일>
# 1. 테스트 계정 115명과 여행(흐름 사용자 100명)을 넣는다
python3 $D/reproduce/run_prod_capacity.py seed --env-file <운영 DB 환경 파일>
# 2. 측정: 확인 1명 → 10명 공개 주소·터널 비교 → 단계 10~100명(터널). 끝나면 터널을 닫고 토큰 파일을 지운다
python3 $D/reproduce/run_prod_capacity.py run --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> \
    --public-base https://<운영 서버> --out $D/raw --private <레포 밖 임시 폴더>
# 3. 표 다시 만들기
python3 $D/reproduce/run_prod_capacity.py report --out $D/raw
# 4. 테스트 계정과 딸린 데이터 정리(분석이 모두 끝난 뒤)
python3 $D/reproduce/run_prod_capacity.py cleanup --env-file <운영 DB 환경 파일>
```

2차(분석 없이 웹 요청만, 50 → 75 → 100명, 단계 사이 30초). 1차 `raw/`를 덮어쓰지 않게 `raw-web/`에 쓴다.

```bash
python3 $D/reproduce/run_prod_capacity.py seed --env-file <운영 DB 환경 파일>
python3 $D/reproduce/run_prod_capacity.py run --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> \
    --public-base https://<운영 서버> --out $D/raw-web --private <레포 밖 임시 폴더> \
    --parts stages --stages 50,75,100 --cooldown 30 --no-analysis
python3 $D/reproduce/run_prod_capacity.py cleanup --env-file <운영 DB 환경 파일>
```

3차(2차 조건에 대안 찾기 0.15, Google 상한 400). `raw-alt/`에 쓴다. 이유와 Google 예상 호출은 상위 README "3차 측정"을 본다.
장소는 2차와 같은 4곳이다. 처음에는 `seed --place-pool-days 3650 --place-pool-max 60`으로 장소를 넓히려 했다. 그런데 조건을 갖춘 장소가 기간과 상관없이 4곳뿐이라 넓혀지지 않았다(`meta.json`의 `trip_place_pool` 장소 4곳, 30일 넘은 사진 0곳). 그래서 아래에는 넓힘 인자를 뺐다. 상한도 처음 잡은 600에서 400으로 낮췄다. 600까지 다 쓰면 이번 달 근처 검색이 Enterprise 무료 월 1,000건을 넘을 수 있기 때문이다.
precheck의 `google_nearby_month`에 상한을 더한 값이 1,000을 넘으면 상한을 더 낮춘다.

```bash
python3 $D/reproduce/run_prod_capacity.py precheck --env-file <운영 DB 환경 파일>   # google_nearby_month, place_pool_photo_any_age 확인
python3 $D/reproduce/run_prod_capacity.py seed --env-file <운영 DB 환경 파일>
python3 $D/reproduce/run_prod_capacity.py run --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> \
    --public-base https://<운영 서버> --out $D/raw-alt --private <레포 밖 임시 폴더> \
    --parts stages --stages 50,75,100 --cooldown 30 --no-analysis --alt-ratio 0.15 --google-cap 400
python3 $D/reproduce/run_prod_capacity.py cleanup --env-file <운영 DB 환경 파일>
```

| 파일 | 무엇 |
|---|---|
| `run_prod_capacity.py` | 토큰(서버 안에서 생성), 터널, 서버 샘플러(2초), 구간 실행·판정·즉시 중단, 로그 수집, 요약 |
| `prod_db.py` | 운영 DB: 읽기 전용 조회 감싸기, 테스트 계정 seed·ids·cleanup(`provider='loadtest-t91'`만) |
| `flow.js` | T88 `flow.js`에서 주소·토큰 파일·결과 폴더·여행 id만 바꾼 것 |
| `sql/precheck.sql` | 시작 전 확인 쿼리 |

- 측정 중 `Ctrl-C`로 멈춰도 터널을 닫고 토큰 파일을 지운 뒤 그때까지의 `meta.json`을 남긴다.
- `--parts check,compare,stages`로 구간을 고를 수 있다. `--stages`는 단계별 사용자 수, `--cooldown`은 단계 사이 쉬는 초, `--no-analysis`는 공유를 보내지 않는다(판정에서 분석 기준이 빠진다).
- `--alt-ratio`는 대안 찾기 비율(기본 0), `--google-cap`은 Google 즉시 중단 상한(기본 80)이다. `seed`의 `--place-pool-days`·`--place-pool-max`는 사진 검색 기간(기본 25일)과 장소 최대 수(기본 60)다. 기본값은 1·2차 그대로다.

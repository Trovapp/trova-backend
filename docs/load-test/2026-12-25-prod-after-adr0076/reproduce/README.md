# 다시 재기 (T107, Windows PowerShell)

12월 15일 T91 `reproduce/`를 복사해 Windows 노트북에서 돌게 고친 도구다. 계획과 기준은 상위 [README](../README.md)에 있다.
모든 명령은 **레포 루트(이 작업 폴더)** 에서 Windows PowerShell로 친다. 비밀 값은 출력하지 않는다.

자리 표시:
- `<운영 DB 환경 파일>`: 레포 밖의 운영 DB 환경 파일(`SPRING_DATASOURCE_URL`·`USERNAME`·`PASSWORD`만 읽는다)
- `<키>`: 운영 서버 ssh 개인 키 파일
- `<user@운영 서버>`: ssh 접속 대상
- `<운영 서버>`: 공개 주소의 호스트(health 확인만 이 주소로 간다)
- `<레포 밖 임시 폴더>`: 토큰 파일을 잠깐 두는 폴더(예: 사용자 폴더 아래 새 폴더). 레포 안이면 도구가 멈춘다

## 준비 (한 번)

| 도구 | 이 노트북 상태 | 도구가 찾는 순서 |
|---|---|---|
| psql | `C:\Program Files\PostgreSQL\18\bin\psql.exe`에 이미 있음(PATH에는 없음) | `PSQL` 환경 변수 → PATH → `C:\Program Files\PostgreSQL\<번호>\bin\psql.exe`(번호 큰 것) |
| k6 | 공식 zip(v2.4.0, 무료)을 `build\tools\k6\k6-v2.4.0-windows-amd64\k6.exe`에 풀어 둠. `build/`는 git에 들어가지 않는다 | `K6` 환경 변수 → PATH → `C:\Program Files\k6\k6.exe`(winget 설치) → `build\tools\k6\*\k6.exe` |
| ssh | Windows OpenSSH `C:\Windows\System32\OpenSSH\ssh.exe` | PATH |
| python | 3.14 | 표준 라이브러리만 쓴다 |

- winget(`winget install --id GrafanaLabs.k6`)은 관리자 확인 창에서 멈춰 zip을 썼다. 관리자 확인을 해 설치되면 `C:\Program Files\k6\k6.exe`가 먼저 쓰인다.
- Windows OpenSSH는 개인 키 파일 권한이 넓으면 키를 쓰지 않는다. 그러면 키 파일 속성에서 본인만 읽게 바꾼다.
- 측정 동안 이 노트북에서 다른 무거운 작업(빌드 전체, 에뮬레이터)을 돌리지 않는다.

## 순서

### 0. 운영에 닿지 않는 확인

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\selftest.py
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py selftest-k6 --out <레포 밖 임시 폴더>
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py report --out docs\load-test\2026-12-15-prod-capacity\raw-web --no-write
```

- `selftest.py`: 판정·중단 조건·200명 조건·503 사유 나누기를 가짜 값으로 확인하고, 12월 15일 2차 남은 메모리 최저를 계산한다. 마지막 줄이 `N/N 통과`여야 한다.
- `selftest-k6`: 닫힌 로컬 포트(127.0.0.1:9)로 1명 5초. k6가 돌고 요약 json에 이 도구가 읽는 지표가 있는지 본다. `k6 확인: 문제 없음`이어야 한다. 운영에 요청을 보내지 않는다.
- `report --no-write`: 12월 15일 폴더에 파일을 쓰지 않고 표만 화면에 낸다. 요청별 홈 값이 없다는 문구가 나와야 한다.

### 1. 시작 전 확인 (읽기 전용)

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py precheck --env-file <운영 DB 환경 파일>
```

마지막 줄이 `시작해도 됨`이어야 한다. 진행 중인 분석이나 남은 이번 시험 계정(`loadtest-t107`)이 있으면 `시작하지 않음`과 이유가 나오고 멈춘다. 다른 시험 계정(2026-12-09 `loadtest` 50명)은 `loadtest_users`에 함께 세어 보여 주고 경고 한 줄만 낸다. 시작은 막지 않는다. 오늘 Gemini 사용(`gemini_today_pt`)과 이번 달 Google 사용도 함께 본다.

### 2. 테스트 계정 215명과 여행 넣기

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py seed --env-file <운영 DB 환경 파일>
```

`users 215`, `place_pool`(4 이상), `trips 200`이 나와야 한다. seed도 남은 이번 시험 계정이나 진행 중인 분석이 있으면 넣지 않고 멈춘다.

### 3. 구간 A (웹 10 → 50 → 100명)

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py run --segment A --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> --public-base https://<운영 서버> --private <레포 밖 임시 폴더>
```

결과는 `docs\load-test\2026-12-25-prod-after-adr0076\raw-a\`에 쓰고 끝나면 `summary.md`를 만든다. 약 11분 걸린다.

### 4. A 표 다시 만들기와 200명 조건 확인

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py report --out docs\load-test\2026-12-25-prod-after-adr0076\raw-a
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py gate-b
```

`gate-b`가 `구간 B를 돌려도 됨`이 아니면 B를 돌리지 않는다. 여기서 사용자에게 100명 결과를 보고한다.

### 5. 구간 B (웹 200명 한 번, 사용자 보고 뒤 따로)

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py run --segment B --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> --public-base https://<운영 서버> --private <레포 밖 임시 폴더>
```

시작할 때 200명 조건을 다시 확인하고, 맞지 않으면 아무 파일도 쓰지 않고 멈춘다. 앱이 재시작하면 바로 k6를 끄고 health 회복을 최대 300초 본다(`raw-b\meta.json`의 `health_recovery`).

### 6. 구간 C (웹 50명 + 영상 분석 3개)

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py precheck --env-file <운영 DB 환경 파일>
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py run --segment C --env-file <운영 DB 환경 파일> --ssh-key <키> --ssh-host <user@운영 서버> --public-base https://<운영 서버> --private <레포 밖 임시 폴더>
```

첫 줄은 오늘 Gemini 사용(`gemini_today_pt`)을 보려는 것이다(테스트 계정이 있어 마지막 줄은 `시작하지 않음`으로 나온다. 정상이다). `run`은 진행 중인 분석 0건과 이번 시험 계정이 215명인지 다시 본다. 흐름 180초 뒤 분석이 끝날 때까지 최대 300초 기다려 약 8분 걸린다. 결과는 `raw-c\`다.

### 7. 정리와 확인

분석이 모두 끝난 뒤 정리한다.

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py cleanup --env-file <운영 DB 환경 파일>
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\run_prod_capacity.py verify-cleanup --env-file <운영 DB 환경 파일>
```

- `cleanup`은 `remaining_loadtest_t107_users 0`으로 끝나야 한다.
- `verify-cleanup`은 읽기 전용 쿼리(`sql\verify_cleanup.sql`)로 남은 테스트 계정, 제목이 `lt107-trip`인 여행과 그 장소, 사용자가 없는 여행 멤버·분석 작업을 센다. 마지막 줄이 `지워짐(모두 0)`이어야 한다. `loadtest_users`는 다른 시험 계정까지 세므로 보여 주기만 하고 판정에서 뺀다. `api_call_logs`는 사용량 기록이라 남긴다.
- 토큰 파일은 `run`이 끝날 때 지운다. `<레포 밖 임시 폴더>`가 비었는지 본다.

### 8. 12월 9일 시험 계정 정리 (측정과 무관한 사후 정리)

2026-12-09에 만든 provider `loadtest` 사용자 50명과 그들이 멤버인 여행 100개를 지운다. 범위는 provider가 정확히 `loadtest`인 사용자와 딸린 행뿐이다(`loadtest-t91`, `loadtest-t107`은 건드리지 않는다). 운영 DB에 닿으므로 매니저만 친다.

```powershell
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\cleanup_loadtest_1209.py preview <운영 DB 환경 파일>
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\cleanup_loadtest_1209.py cleanup <운영 DB 환경 파일>
python docs\load-test\2026-12-25-prod-after-adr0076\reproduce\cleanup_loadtest_1209.py verify <운영 DB 환경 파일>
```

- `preview`(읽기 전용): `guard_users_ok 1`, `guard_trips_ok 1`(사용자 50명, 여행 100개), `block_*`가 모두 0이고 마지막 줄이 `정리해도 됨`이어야 한다. `delete_<표>`는 그 표에서 지워질 행 수다. `block_*`는 실제 사용자가 멤버·소유자인 여행, 실제 사용자의 알림·재구성·초안이 그 여행을 참조하는 경우, 시험 계정의 작업·저장 장소를 실제 사용자 행이 참조하는 경우, 12월 9일이 아닌 날 만든 `loadtest` 계정, 분석 ID가 있는 분석 동의다. 하나라도 0이 아니면 `멈춤:`과 이유가 나오고 아무것도 지우지 않는다.
- `cleanup`: 미리보기를 다시 돌려 통과일 때만 한 트랜잭션으로 지운다. DB 안에서도 같은 조건을 다시 보고 아니면 전부 되돌린다. `remaining_loadtest_users 0`으로 끝나야 한다.
- `verify`(읽기 전용): 남은 `loadtest` 사용자와, 사용자·여행·일정이 없어진 행을 표마다 센다. 마지막 줄이 `지워짐(모두 0)`이어야 한다.
- 지우는 순서(참조하는 쪽 → 참조되는 쪽, `prod_db.py` CLEANUP과 같은 방식): notifications → user_preference_signals → user_preferences → trip_replan_jobs → draft_replay_keys → trip_drafts → deferred_draft_requests → trip_places → itineraries → trip_activity → trip_share_links → trip_members → trips → bookmarks → bookmark_folders → saved_places → video_analysis_results → processing_jobs → user_consents → analytics_consents → share_keys → push_subscriptions → expo_push_tokens → users. `api_call_logs`·`admin_action_logs`는 사용량·감사 기록이라 남긴다.

## 멈추기

- 측정 중 `Ctrl-C`: k6(다른 프로세스 묶음)를 끄고, 터널을 닫고, 토큰 파일을 지운 뒤 그때까지의 `meta.json`을 남긴다.
- 같은 결과 폴더에 `meta.json`이 이미 있으면 덮어쓰지 않고 멈춘다. 다시 재려면 폴더를 옮기거나 `--out`으로 다른 폴더를 준다.

## 파일

| 파일 | 무엇 |
|---|---|
| `run_prod_capacity.py` | 토큰(서버 안에서 생성), 터널, 서버 샘플러(2초), 구간 A·B·C 실행·판정·즉시 중단, 503 사유 카운터, 로그 수집, 표 |
| `prod_db.py` | 운영 DB: psql 찾기(Windows), 읽기 전용 조회 감싸기, 테스트 계정 seed·ids·cleanup(`provider='loadtest-t107'`만) |
| `flow.js` | 12월 15일 `flow.js`에 홈 요청별 기록과 상태 0 나누기만 더한 것(요청·비율·시간은 그대로) |
| `cleanup_loadtest_1209.py` | 12월 9일 시험 계정(provider `loadtest` 정확 일치) 미리보기·정리·확인 |
| `selftest.py` | 운영에 닿지 않는 확인(가짜 값, 정리 SQL 범위 검사 포함) |
| `sql/precheck.sql` | 시작 전 확인 쿼리 |
| `sql/verify_cleanup.sql` | 정리 뒤 확인 쿼리 |

## 12월 15일 도구에서 Windows용으로 바꾼 곳

- psql·k6 위치를 Windows 설치 경로에서도 찾는다.
- KST를 고정 +09:00으로 둔다(Windows 파이썬에는 시간대 자료가 없을 수 있다).
- psql에는 SQL을 UTF-8 바이트로 넘기고(`PGCLIENTENCODING=UTF8`) 출력도 UTF-8로 읽는다. ssh·k6 출력도 UTF-8로 읽는다. 화면 출력도 UTF-8로 맞춘다.
- 서버로 보내는 샘플러 셸은 바이트로 보내 줄 끝이 LF로만 간다(글자 모드면 Windows가 CRLF로 바꿔 서버 bash가 깨진다). 서버에서 도는 `bash -s` 샘플러 내용은 그대로다.
- k6는 새 프로세스 묶음으로 띄우고 멈출 때 `CTRL_BREAK`를 보낸다. k6는 이를 SIGINT처럼 받아 요약을 쓴다. 30초 안에 끝나지 않으면 강제로 끈다.
- k6에 넘기는 경로는 `C:/...` 꼴로 바꿔 넘긴다.

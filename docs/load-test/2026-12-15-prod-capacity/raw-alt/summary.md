# T91 결과 요약(자동 생성)

- 시작 2026-12-15 10:58:10 / 끝 2026-12-15 11:10:20 (KST)
- 버틴 최대 사용자: 100명
- 멈춘 이유: 없음(마지막 단계까지 통과)
- Gemini(시작 뒤): {'calls': 33, 'attempts': 33, 'c429': 0, 'retried': 0, 'failed': 0}
- Google 장소(시작 뒤): {'calls': 92, 'attempts': 92, 'failed': 0}
- 시작 때 확인값: {'loadtest_users': '165', 'loadtest_t91_users': '115', 'jobs_in_progress': '0', 'drafts_in_progress': '0', 'cached_place_pool': '4', 'gemini_today_pt': '442', 'google_places_month': '481', 'google_nearby_month': '459', 'place_pool_photo_any_age': '4', 'now_kst': '2026-12-15 10:58:10.090663'}
- 실행 옵션: {'parts': ['stages'], 'stages': [50, 75, 100], 'cooldown_s': 30, 'no_analysis': True, 'stage_seconds': 180, 'alt_ratio': 0.15, 'google_cap': 400}
- 여행 장소: {'places': 4, 'photo_older_30d': 0}

| 구간 | 경로 | 사용자 | 분석 | 판정 | 요청 | 성공 | p50 초 | p95 초 | p99 초 | 5xx | 응답 없음 | 503 | 429 | 4xx | SSE 유지 | 분석 결과 | 서버 CPU % | steal % | java 코어 | sshd 코어 | caddy 코어 | 남은 메모리 최저 MiB | 서비스 메모리 최대 MiB | swap 최대 MiB | 파이썬 최대 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| stage-u50 | 터널 | 50 | 0 | 통과 | 3382 | 3382 | 0.18 | 0.49 | 1.03 | 0 | 0 | 0 | 0 | 0 | 73 | - | 17.5 | 8.6 | 0.17 | 0.021 | 0.001 | 142.5 | 471.4 | 105.0 | 0 |
| stage-u75 | 터널 | 75 | 0 | 통과 | 4967 | 4967 | 0.25 | 1.17 | 1.74 | 0 | 0 | 0 | 0 | 0 | 105 | - | 33.4 | 19.1 | 0.385 | 0.055 | 0.001 | 132.3 | 475.4 | 107.0 | 0 |
| stage-u100 | 터널 | 100 | 0 | 통과 | 6553 | 6553 | 0.38 | 1.49 | 2.02 | 0 | 0 | 0 | 0 | 0 | 148 | - | 43.8 | 26.1 | 0.562 | 0.093 | 0.001 | 131.6 | 483.3 | 108.0 | 0 |

## 실패·중단 사유


## 단계별 요청 종류(p95 초 / 수 / 503 / 429 / 응답 없음)

- stage-u50: home 0.37/1648/0/0/0, trip 0.37/890/0/0/0, place_detail 0.58/325/0/0/0, photo 0.67/325/0/0/0, memo 0.93/114/0/0/0, order 0.53/27/0/0/0, gap 0.21/29/0/0/0, alternatives 1.87/24/0/0/0
- stage-u75: home 0.97/2496/0/0/0, trip 1.23/1270/0/0/0, place_detail 1.25/477/0/0/0, photo 1.31/477/0/0/0, memo 1.36/131/0/0/0, order 1.29/43/0/0/0, gap 0.84/42/0/0/0, alternatives 1.13/31/0/0/0
- stage-u100: home 1.43/3280/0/0/0, trip 1.42/1725/0/0/0, place_detail 1.51/617/0/0/0, photo 1.62/617/0/0/0, memo 1.59/169/0/0/0, order 1.99/60/0/0/0, gap 1.36/49/0/0/0, alternatives 1.40/36/0/0/0

## 외부 호출(api_call_logs, 시작 뒤)

| provider | operation | 호출 | 시도 | 실패 |
|---|---|---|---|---|
| gemini | place-embedding-batch | 33 | 33 | 0 |
| google-places | nearby-search-alternative | 92 | 92 | 0 |

앱 로그 건수: {'since_epoch': 1797299840, 'until_epoch': 1797300621, 'error': 0, 'warn': 0, 'server_busy': 0, 'heavy_reject': 0, 'gemini_429': 0, 'http_429': 0, 'oom': 0}

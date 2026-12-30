# T107 결과 요약(자동 생성): raw-e1

- 구간 E, 시작 2026-12-31 01:23:12 / 끝 2026-12-31 01:27:18 (KST)
- 버틴 최대 사용자: 50명
- 멈춘 이유: 없음(마지막 단계까지 통과)
- Gemini(시작 뒤): {'calls': 12, 'attempts': 14, 'c429': 0, 'retried': 2, 'failed': 0}
- Google 장소(시작 뒤): {'calls': 26, 'attempts': 26, 'failed': 0}
- 시작 때 확인값: {'loadtest_users': '215', 'loadtest_t107_users': '215', 'jobs_in_progress': '0', 'drafts_in_progress': '0', 'cached_place_pool': '5', 'gemini_today_pt': '0', 'google_places_month': '578', 'google_nearby_month': '552', 'place_pool_photo_any_age': '5', 'now_kst': '2026-12-31 01:23:12.906481'}
- 실행 옵션: {'segment': 'E', 'stages': [50], 'analyses': 3, 'cooldown_s': 0, 'stage_seconds': 180, 'alt_ratio': 0.15, 'google_cap': 100, 'gemini_cap': 450, 'platform': 'darwin'}
- 여행 장소: {'places': 5, 'photo_older_30d': 0}

## 단계별 전체(흐름 요청, SSE 제외)

| 단계 | 판정 | 요청 | p50 초 | p95 초 | p99 초 | 오류율 | 5xx | 응답 없음(시간 초과/연결 등) | 503 | 429 | 4xx | 남은 메모리 최저 MiB | 12월 15일 2차 p95 초 | 12월 15일 2차 오류율 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| e-u50 | 통과 | 3369 | 0.26 | 1.10 | 2.67 | 0.00% | 0 | 0 | 0 | 0 | 0 | 158.8 | 0.49 | 0.00% |

12월 15일 2차 전체: 50명 p95 0.49초 오류율 0.00%, 75명 p95 0.52초 오류율 0.08%, 100명 p95 1.31초 오류율 0.00%. 비교는 50명·100명만 한다(75명은 이번에 돌리지 않음).

## 홈 화면 요청 8개(요청별 중앙값 / p95, 초)

| 요청 | 50명 |
|---|---|
| `GET /api/auth/me` | 0.19 / 0.95 (208건) |
| `GET /api/me/analytics-consent` | 0.19 / 0.81 (208건) |
| `GET /api/notifications` | 0.21 / 1.09 (208건) |
| `GET /api/bookmarks` | 0.21 / 0.98 (208건) |
| `GET /api/trips` | 0.26 / 1.17 (208건) |
| `GET /api/trip-drafts/auto` | 0.22 / 1.09 (208건) |
| `GET /api/places` | 0.16 / 0.90 (208건) |
| `GET /api/places/pending` | 0.17 / 0.90 (208건) |

- 12월 15일 원본에 요청별 값 없음(k6 요약에 홈 8개를 묶은 `lat_home`만 있다). 그래서 요청별 비교 칸은 없고 아래 묶음 값만 나란히 둔다.

홈 8개를 묶은 값(`lat_home`, 중앙값 / p95, 초):

| | 50명 | 12월 15일 50명 | 12월 15일 75명 | 12월 15일 100명 |
|---|---|---|---|---|
| 홈 묶음 | 0.20 / 1.01 | 0.16 / 0.39 | 0.15 / 0.38 | 0.24 / 1.20 |

## 503 거절 사유별

사유는 응답 본문에 없다(본문 code는 언제나 `SERVER_BUSY`). 서버 지표 카운터를 구간 앞뒤로 읽은 차이다. 카운터는 실제 사용자 거절도 함께 센다.

| 단계 | k6가 받은 503 | 503 난 요청 종류 | 대기 줄 가득(queue_full) | 대기 시간 초과(wait_timeout) | 대기 중 끊김(interrupted) | 무거운 경로(lane/reason) | 서버 합계 | 비고 |
|---|---|---|---|---|---|---|---|---|
| e-u50 | 0 | - | 0 | 0 | 0 | 0 | 0 |  |

## 구간 B(200명) 판단용 남은 메모리

- 12월 15일 2차 최저(원본 샘플 직접 계산, 단계 동안): 123.5MiB, 단계별 {'stage-u100': 123.5, 'stage-u50': 142.6, 'stage-u75': 131.4}

## 실패·중단 사유


## 단계별 요청 종류(p95 초 / 수 / 503 / 429 / 응답 없음)

- e-u50: home 1.01/1664/0/0/0, trip 0.83/895/0/0/0, place_detail 1.32/321/0/0/0, photo 1.47/321/0/0/0, memo 1.01/89/0/0/0, order 1.97/27/0/0/0, gap 0.47/26/0/0/0, alternatives 0.95/26/0/0/0

## 서버 지표(구간 전체)

| 단계 | 서버 CPU % | steal % | java 코어 | sshd 코어 | java RSS 최대 MiB | swap 최대 MiB | 분석 파이썬 최대 | 분석 결과 |
|---|---|---|---|---|---|---|---|---|
| e-u50 | 41.6 | 28.1 | 0.45 | 0.027 | 446.1 | 132.0 | 3 | DONE 65초, DONE 105초, DONE 88초 |

## 외부 호출(api_call_logs, 시작 뒤)

| provider | operation | 호출 | 시도 | 실패 |
|---|---|---|---|---|
| gemini | extract_places.collect | 3 | 3 | 0 |
| gemini | extract_places.filter | 3 | 4 | 0 |
| gemini | select_place_match | 2 | 2 | 0 |
| gemini | trip-plan.draft | 3 | 3 | 0 |
| gemini | verify_places | 1 | 2 | 0 |
| google-places | nearby-search-alternative | 26 | 26 | 0 |
| kakao | address_search | 2 | 2 | 0 |
| kakao | keyword_search | 8 | 8 | 0 |
| kakao | keyword_search_near | 3 | 3 | 0 |

앱 로그 건수: {'since_epoch': 1798647742, 'until_epoch': 1798648039, 'error': 3, 'warn': 1, 'server_busy': 0, 'heavy_reject': 0, 'gemini_429': 0, 'http_429': 0, 'oom': 0}

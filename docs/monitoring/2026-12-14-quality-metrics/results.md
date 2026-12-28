# 정답지 100개로 품질 지표 검증 (T89, 2026-12-14 운영)

지표 설명은 [README.md](README.md). 여기는 그 지표가 실제 오답과 같이 움직이는지 운영에서 잰 결과다.

## 측정 방법

- 환경: **운영 서버**(PR #650 병합 `aa4fd8d8` 배포본). 2026-12-14 19:26~20:54 KST.
- 입력: 정답지 100개(`eval/extraction/videos.csv`의 `selected=Y`). 유튜브 쇼츠와 인스타 릴스.
- 테스트 계정으로 운영 `POST /api/shares`에 `reanalyze=true`로 넣었다. 같은 영상 결과 재사용을 피하려는 것이다.
- 동시 1~2개. Gemini 호출은 재시도 포함 398회였다.
- Gemini 429 한도 오류는 1건이었다. 19:32 KST에 분석 뒤 자동 일정 초안(`trip-plan.draft`)에서 났고, 재시도 3회 뒤 실패했다(`results/progress.log`의 "한도 오류 1건"). 동시 1개, 30초 간격으로 바꾼 뒤로는 0건이었다. 장소 분석 자체(`extract_places.*`)에서는 429가 없었다.
- 영상별 결과는 DB에서, 품질 지표는 서버 로그의 `품질:` 줄에서 작업 ID로 맞췄다(`reproduce/t89_join.py`).
- 채점은 `eval/extraction/score.py` 자동 채점이다. 사람 확인은 하지 않았다.

## 결과 분류

| outcome | 영상 수 |
|---|---|
| `places` | 94 |
| `zero_all_dropped` | 2 |
| `zero_not_travel` | 2 |
| `zero_no_candidate` | 1 |
| `download_failed` | 1 |
| `timeout`·`gemini_failed`·`error` | 0 |

Grafana Cloud 값과 같았다. 0곳 비율은 5.05%다(5 / 99, 받기 실패는 분모에서 뺌). 화면은 `results/grafana-analysis-quality.jpg`.

## 0곳으로 끝난 6개

| 영상 | outcome | 정답 장소 | 판정 |
|---|---|---|---|
| 5 | `zero_all_dropped` | 없음 | 맞음 |
| 15 | `zero_all_dropped` | 없음 | 맞음 |
| 91 | `zero_not_travel` | 없음 | 맞음 |
| 38 | `zero_not_travel` | 1곳 | 놓침. 장소 영상 아님으로 잘못 봤다 |
| 49 | `zero_no_candidate` | 1곳 | 놓침. 1차 후보가 없었다 |
| 101 | `download_failed` | 1곳 | 놓침. 인스타 다운로드 실패 |

6개 중 3개는 맞는 판정이고 3개는 진짜 놓침이다.

## 영상 통째 놓침과 결과 분류

정답을 하나도 못 맞힌 영상은 19개다. 그중 결과 분류(`places`가 아님)로 잡힌 것은 3개다(38, 49, 101).
나머지 16개는 장소를 냈지만 틀렸다. 비슷한 이름의 다른 가게를 잡은 경우가 많다. 결과 분류만으로는 이 16개를 볼 수 없다.

## 후보 탈락 수와 놓침

`places` 영상만 본다. 놓침 비율은 정답 장소 중 못 맞힌 비율이다.

| 탈락 수 | 놓침 |
|---|---|
| 0 | 32% (6/19) |
| 1 이상 | 22% (37/168) |
| 3 이상 | 27% (20/73) |

탈락이 많다고 놓침이 늘지 않았다. 관계가 없어 대시보드에서 "평균 빠진 후보 수" 패널을 뺐다. 지표 기록은 그대로 둔다.

## 카카오 이름 불일치와 오탐

오탐 비율은 저장 장소 중 정답에 없는 장소 비율이다.

| 이름 불일치 | 오탐 |
|---|---|
| 있음 | 33% (20/60) |
| 없음 | 21% (33/158) |

불일치가 있으면 오탐이 조금 높다. 약한 신호라 대시보드에만 두고 경보는 걸지 않았다.

## 자동 채점

| 재현율 | 정밀도 | 확인 필요 |
|---|---|---|
| 0.758 | 0.731 | 21건 미검토 |

12-11 기록의 재현율 0.92, 정밀도 0.85는 사람 확인을 거친 값이다. 이번 값은 확인 필요 21건을 검토하지 않은 자동 채점이라 바로 비교하지 않는다. 확인 필요 목록은 `results/review_needed.csv`.

## 경보 기준

측정 뒤 21:35 KST에 Cloud에 켰다. 저장본은 `monitoring/grafana-cloud/alerting/rules-trova-analysis-quality.json`.

| 경보 | 기준 | 근거 |
|---|---|---|
| `TrovaAnalysisZeroPlacesRateHigh` | 6시간 분석 5건 이상이고 0곳 비율 30% 초과가 30분 지속 | 측정 때 평소 5% |
| `TrovaAnalysisGeminiFailed` | Gemini 실패로 끝난 분석 1시간 2건 초과 | 측정 때 0건 |

## 진행 중 겪은 것

- 동시 2개로 넣자 분석 뒤 자동 일정 초안에서 Gemini 429가 1건 났다. 그 뒤 동시 1개, 30초 간격으로 바꿨다(`results/progress.log` 19:32).
- 계정당 주 10건 한도(`app.quota.shares-per-week`)에 걸려 테스트 계정을 60개로 늘렸다.
- 영상 하나에 Gemini 호출이 재시도를 포함해 약 4회였다(100개에 398회).

## 파일

- `results/score.json`: 자동 채점 결과(영상별 `per_run` 포함).
- `results/joined.json`: 영상별 채점과 품질 로그 줄을 맞춘 표.
- `results/quality-lines.txt`: 서버 로그의 `품질:` 줄.
- `results/review_needed.csv`: 자동 채점이 판정하지 못한 21건.
- `results/meta.json`, `results/progress.log`: 실행 설정과 진행 기록. 테스트 계정 ID는 지웠다.
- `results/grafana-analysis-quality.jpg`: 측정 뒤 Cloud 대시보드.
- `reproduce/t89_prod_run.py`, `reproduce/t89_join.py`: 측정·맞추기 스크립트. 서버 주소는 `TROVA_BASE_URL`, 계정 ID와 경로는 인자로 받는다.
- 영상별 원자료(`raw/`)는 사용자 ID 칸이 있어 레포에 넣지 않았다.

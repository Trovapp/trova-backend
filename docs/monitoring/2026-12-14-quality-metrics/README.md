# 영상 분석 품질 지표 (T89, 2026-12-14)

분석이 틀려도 에러가 아니라 기존 지표(p95·5xx·단계 시간)로는 안 잡힌다. 분석 한 건이 끝날 때마다 "놓쳤을 가능성"을
Micrometer로 남겨 기존 OTLP 직접 전송([ADR 0039](../../adr/0039-direct-otlp-metrics-and-external-health-check.md))으로 Grafana Cloud에 보낸다.
조회 API·과부하 제어는 건드리지 않았고, 저장·응답·실패 처리(사용자에게 보이는 실패 문구 포함)는 그대로다. 지표 기록 실패는 삼킨다.

## 지표

| 지표 (Prometheus 이름, 추정) | 종류 | 라벨 | 기록 위치 |
|---|---|---|---|
| `trova.analysis.result` (`trova_analysis_result_total`) | 카운터 — 분석 한 건이 끝날 때 1 | `platform`, `outcome` | `AnalysisQualityMetrics.record` ← `PlaceExtractionService.analyze`의 세 끝(장소 0곳·저장 완료·예외) |
| `trova.analysis.places` (`trova_analysis_places_sum`·`_count`) | 분포 — 저장한 장소 수. 장소 0곳 판정은 0, 실패는 기록 안 함 | `platform` | 같음 |
| `trova.analysis.candidates.dropped` (`trova_analysis_candidates_dropped_sum`·`_count`) | 분포 — 1차 후보 수 − 저장 장소 수. 1차 후보 수를 알고 결과가 0 이상일 때만 | `platform` | 같음 |
| `trova.geocode.name_mismatch` (`trova_geocode_name_mismatch_total`) | 카운터 — 카카오 이름이 모델이 낸 어느 이름과도 맞지 않은 장소 수 | `platform` | 지오코딩 직후(재검토·검증 전) `AnalysisQualityMetrics.countNameMismatches`, 분석 끝에 함께 기록 |
| `trova.api_call.retries` (`trova_api_call_retries_total`) | 카운터 — 외부 호출 재시도 횟수(시도 횟수 − 1) | `provider`, `operation` | `ApiCallLogService.record`(시도 횟수를 아는 호출만. Python 파이프라인과 Java Gemini 호출 모두, `operation`으로 구분) |

Prometheus 이름은 기존 대시보드의 `trova_analysis_execution_seconds_count`·`trova_queue_dead_letter_total`처럼 바뀐다고 보고 적었다. 배포 뒤 Explore에서 한 번 확인한다.

`platform`은 주소로 정한다: `youtube`(youtube.com·youtu.be), `instagram`(instagram.com), `other`.

### 라벨 조합 수(카디널리티)

| 지표 | 조합 | 시계열(요약은 sum·count·max) |
|---|---|---|
| `trova.analysis.result` | platform 3 × outcome 8 = 24 | 24 |
| `trova.analysis.places` | 3 | 9 |
| `trova.analysis.candidates.dropped` | 3 | 9 |
| `trova.geocode.name_mismatch` | 3 | 3 |
| `trova.api_call.retries` | provider × operation 중 재시도가 실제로 난 것만 — `trova.api_call`의 provider·operation 고정 문자열 안 | 실측 몇 개(Gemini 호출 종류 수 이하) |

앞의 네 지표는 33개 조합을 시작 때 0으로 미리 등록한다(첫 분석 전에도 `increase()`가 0으로 보이게). 영상 ID·주소·사용자 ID는 라벨에 넣지 않는다.

## outcome 분류와 근거

| outcome | 판정 | 근거(코드 경로) |
|---|---|---|
| `places` | 장소 1곳 이상 저장(`completeAnalysis`가 true) | `PlaceExtractionService.analyze` — 저장은 추출 장소 전부(좌표를 못 찾거나 검증에서 비운 장소도 좌표 없이 저장된다) |
| `zero_not_travel` | 실패 문구에 `NOT_PLACE_CONTENT` | `extract_places.py`가 1차 "장소 영상 아님"(단서 없음) 또는 단서가 있어 2차까지 봤는데도 0곳일 때 남기는 표식. 사용자 문구 `NOT_PLACE_CONTENT_MESSAGE`와 같은 분기 |
| `zero_no_candidate` | 파이프라인이 장소 0곳 + 1차 후보 수 0 | 새 결과 필드 `candidateCount`(아래) |
| `zero_all_dropped` | 파이프라인이 장소 0곳 + 1차 후보 수 > 0 | 2차(거르기)가 모두 빼거나 `exclude_known_non_destinations`가 모두 뺌. Java는 장소를 빼지 않으므로(좌표만 비움) 이 경로는 Python에서만 생긴다 |
| `timeout` | `PipelineException.Source.TIMEOUT` | `PipelineRunner`의 5분 실행 제한 |
| `gemini_failed` | 실패 문구에 `GEMINI_DAILY_QUOTA_EXCEEDED`(하루 한도 429), 또는 `Source.GEMINI` | `PipelineRunner.failureSource`: stderr의 마지막 Gemini 호출 기록(`TROVA_API_LOG`)이 실패(재시도 끝 실패·분당 429 재시도 소진·재시도 안 하는 4xx·네트워크), 또는 `self-repair 재질의 이후에도 실패`·`Unexpected Gemini response shape` |
| `download_failed` | `SOURCE_RATE_LIMITED`(인스타 429)·`SOURCE_UNAVAILABLE`(비공개·삭제)·`NO_MEDIA`, 또는 `Source.DOWNLOAD` | `failureSource`: stderr에 `yt-dlp 다운로드 실패`·`yt-dlp가 영상 파일을 만들지 못했습니다` |
| `error` | 그 밖 | ffmpeg 실패, Python 예외, 출력 파싱 실패, DB 오류 등 |

판정 순서: 장소 아님 → 시간 초과 → 하루 한도 → 받기 → Gemini → 그 밖. 받기를 Gemini보다 먼저 보는 이유: 유튜브 링크를 Gemini가 못 봐서(403)
내려받기로 바꾼 뒤 내려받기도 실패하면 stderr에 Gemini 실패 기록이 먼저 남아 있다.

실패 문구 한 줄(`failureSummary`)만으로는 나눌 수 없어 stderr 전체를 본다 — Gemini 오류 본문은 여러 줄 JSON이라 마지막 줄이 `}`이고,
yt-dlp 실패도 마지막 줄은 yt-dlp의 `ERROR:` 줄이다. 그래서 `PipelineRunner`가 실패 위치(`PipelineException.Source`)를 예외에 붙인다(문구는 그대로).

### 1차 후보 수 (`candidateCount`)

`extract_places.py`가 1차(후보 모으기) 직후 `EXTRACTION_STATS["candidates"]`에 후보 수를 남기고, `run_pipeline.py`가 결과 JSON에
`candidateCount`로 싣는다(1차 전에 끝나면 싣지 않음). 추출 동작에는 쓰지 않는다. Java는 `PipelineOutput.candidateCount`로 받는다.

### 구분하지 못하는 경로 (억지로 나누지 않음)

- **2차 Gemini 실패 → 1차 후보로 진행**(#625): 실패로 끝나지 않으므로 `places`(또는 0곳)로 남는다. 2차 실패 자체는 `trova.api_call{success=false}`에만 보인다.
- **재검토·검증(Java 쪽 Gemini) 실패**: 건너뛰고 완료하므로 outcome에 안 나온다. 검증 실패로 좌표만 비운 장소도 `places`에 포함된다(좌표 없는 장소 수는 이 작업에서 넣지 않음).
- **429와 5xx 재시도**: `trova.api_call.retries`는 재시도 횟수만 센다. Python 호출 기록에 상태 코드가 없어 나누지 않았다. 하루 한도 429로 끝난 분석은 `gemini_failed`.
- **장소 아님(`zero_not_travel`)의 후보 수**: 예외로 끝나 결과 JSON이 없다. 그래서 `dropped`는 남기지 않는다(장소 수는 0으로 남긴다).
- **후보 수를 모르는 장소 0곳**: 예전 스크립트 출력이면 `zero_no_candidate`로 둔다. 같은 배포(Java·Python 함께)에서는 생기지 않는다.
- **기록하지 않는 끝**: 결과 저장을 건너뛴 작업(그 사이 삭제·다른 경로가 끝냄, `trova.analysis.execution{outcome=discarded}`)과
  같은 영상 결과 재사용(`trova.analysis.reuse`, 분석을 하지 않음). 같은 영상 합류 대기도 분석이 아니라 기록하지 않는다.
- **`gemini_failed`와 `error`의 경계**: Python이 마지막 Gemini 호출을 성공으로 남긴 뒤 다른 이유로 죽으면 `error`다.

## 영상별로 맞춰 보기

지표는 합계라 영상별로 맞출 수 없다. DB만으로는 다음이 안 된다: 장소 0곳의 두 가지(`zero_no_candidate`·`zero_all_dropped`)는 실패 문구가 같고
(`영상에서 장소를 찾지 못했어요`) 1차 후보 수는 저장하지 않는다. Gemini 실패·받기 실패·그 밖은 같은 원문 실패 문구 칸에 섞인다. 저장 장소 수도 사용자가 나중에 지우면 바뀐다.

그래서 **분석 끝 로그 한 줄**을 남긴다(값만, 주소·사용자 정보 없음):

```
ProcessingJob 1234 품질: platform=youtube outcome=places places=5 candidates=8 dropped=3 nameMismatch=1
ProcessingJob 1235 품질: platform=instagram outcome=timeout places=- candidates=- dropped=- nameMismatch=0
```

`-`는 모름(실패라 장소 수 없음, 1차 전에 끝나 후보 수 없음). 정답지 100개를 운영 API로 넣을 때 응답의 작업 ID를 적어 두고, 서버 로그에서 `품질:` 줄을 작업 ID로 찾는다.
운영 로그를 Loki로 보내는 alloy는 평소 꺼 둔다([grafana-cloud README](../../../monitoring/grafana-cloud/README.md)) — 측정할 때 켜거나 서버 로그에서 직접 찾는다.

로그를 못 구했을 때 DB로 대략 맞추는 SQL(장소 0곳 두 가지와 Gemini·그 밖은 근사):

```sql
select j.id,
       j.source_platform,
       case
         when j.analysis_status = 'DONE' then 'places'
         when j.error_message = '여행·맛집을 소개하는 영상이 아닌 것 같아요' then 'zero_not_travel'
         when j.error_message = '영상에서 장소를 찾지 못했어요' then 'zero_no_candidate|zero_all_dropped'
         when j.error_message like '파이프라인 실행 시간 초과%' then 'timeout'
         when j.error_message = '오늘 AI 분석 한도를 다 썼어요' then 'gemini_failed'
         when j.error_message in ('인스타그램이 잠시 요청을 막았어요',
                                  '볼 수 없는 게시물이에요 (비공개·삭제·로그인 필요)',
                                  '게시물에서 영상이나 사진을 받지 못했어요') then 'download_failed'
         when (select a.success from api_call_logs a
                where a.job_id = j.id and a.provider = 'gemini'
                order by a.id desc limit 1) = false then 'gemini_failed(근사)'
         else 'error(근사)'
       end as outcome,
       (select count(*) from saved_places p where p.processing_job_id = j.id) as places_now,
       (select coalesce(sum(a.attempts - 1), 0) from api_call_logs a
         where a.job_id = j.id and a.provider = 'gemini' and a.attempts > 1) as gemini_retries
  from processing_jobs j
 where j.id in (/* 정답지 작업 ID */)
   and j.reused_from_job_id is null
 order by j.id;
```

## 대시보드·경보 (Cloud 반영 완료)

처음에는 `monitoring/grafana-cloud/proposals/`에 초안만 두었다. 2026-12-14 정답지 100개 운영 측정([results.md](results.md)) 뒤 21:35 KST에 Cloud에 켰고, 저장본을 복구 경로로 옮겼다. 초안은 지웠다.

- `monitoring/grafana-cloud/dashboards/trova-analysis-quality.json`: outcome별 시간당 막대, 장소 0곳 비율, 평균 장소 수, 이름 불일치 비율, Gemini 재시도. 초안에 있던 "평균 빠진 후보 수" 패널은 놓침과 관계가 없어 뺐다.
- `monitoring/grafana-cloud/alerting/rules-trova-analysis-quality.json`: 2개 모두 활성. 장소 0곳 비율은 6시간 분석 5건 이상이고 30% 초과가 30분 이어질 때(측정 때 평소 5%). Gemini 실패는 1시간 2건 초과. 이름 불일치는 약한 신호라 경보를 걸지 않았다.

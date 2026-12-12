# 9단계 — 영상 분석 CPU 줄이기 (T87)

상태: **구현·로컬 측정 끝(2026-12-12), 정확도 평가 통과(2026-12-12 맥, 6절)**. 맥 Docker 측정(7절)은 준비만 끝 — 매니저가 돌린다.

## 한 줄 요약

인스타 릴스 분석 CPU는 거의 다 자식 프로세스(yt-dlp·ffmpeg)이고, 그중 가장 큰 몫은 **프레임 뽑기 디코딩**이다.
(1) 8구간 중 **그 구간 안에 키프레임이 있는 구간은 키프레임 한 장만 풀어서** 뽑고, (2) 소리가 AAC면 **mp3로 다시 인코딩하지 않고 그대로 옮긴다**.
로컬(합성 영상, 20초 이상)에서 프레임+소리 단계 자식 CPU가 **−66~−84%**, 17초 영상은 소리만 줄어 −7%.

## 1. 원인 — 단계별 CPU 몫

### 1-1. T83 한계 측정 원자료(`../07-memory-aware-limits/raw/limit-mac/`)로 나눌 수 있는 것

- **앱 로그 `Python 자원`**(완료된 인스타 분석 10건): Python 자체 CPU 93~186ms, **자식 CPU 1,485~4,517ms**. 유튜브 링크 직접(자식 없음)은 자식 84~141ms.
  → 분석 CPU의 95% 이상이 자식(yt-dlp·ffmpeg·ffprobe)이다. Gemini 요청 준비(`요청 parts` 0.1~406ms·`요청 JSON`)는 벽시계이고 100ms 단위로 뛰는 것은 CPU 제한(CFS) 대기다 — Python CPU 합계가 0.2초 안이라 무시할 크기.
- **`procs.jsonl`**: 프로세스 종류별 개수·RSS만 있고 CPU가 없다. **`cgroup.jsonl`**: CPU가 컨테이너 전체(JVM 포함)라 분석을 따로 뗄 수 없다. → **단계별 CPU는 원자료로 직접 나눌 수 없었다**(그래서 아래 3절 앱 로그에 단계 CPU를 더했다).
- 대신 **단계별 벽시계**(앱 로그 `단계 시간`, 0.125 CPU·포화라 CPU 몫의 근사): 인스타 10건 합 download 211.8초(33.6%) · audio 53.8초(8.5%) · **frames 364.9초(57.9%)**.
  download에는 네트워크 대기가 섞여 CPU 몫은 이보다 작다.

### 1-2. 운영에서 직접 잰 단계별 CPU(#350, `docs/monitoring/2026-11-09-reel-cpu-stages/`)

| 릴스 | yt-dlp | 오디오(ffprobe+ffmpeg) | 프레임 | 합 |
|---|---|---|---|---|
| DQRNtv2kvpJ 17초 vp9 540(전체 디코딩) | 3.8초 | 1.1초 | 4.3~6.3초 | 약 9~11초 |
| DeBanBWpxgq 32초 vp9 720(지점 이동) | 4.2초 | 1.6초 | 9.6초 | 15.4초 |
| DX-rrm8BHCr 46초 h264(프레임만, #323 bench) | – | – | 18.0초 | – |

- **프레임 53~64%**, yt-dlp 25~39%, 오디오 약 8~10%. 두 자료가 같은 순서를 가리킨다.

### 1-3. 단계별 코드 읽기

| 단계 | 지금 하는 일 | 판단 |
|---|---|---|
| 내려받기(yt-dlp) | `-f bv*+ba/b -S res~620` — 540 있으면 540, 없으면 720(#350). 영상·소리 DASH를 따로 받아 ffmpeg로 **복사 병합(`-c copy`, 재인코딩 없음)** | 해상도는 이미 필요한 최소. CPU는 yt-dlp 켜기(운영 풀어 둔 뒤 0.6~0.75초)·추출기·병합. 코드로 줄일 몫 작음 |
| 소리 | ffprobe로 소리 유무 → AAC 풀기 → 16kHz 모노 리샘플 → **libmp3lame 64k 인코딩** | 디코딩+인코딩이 통째로 든다. 원본이 AAC면 필요 없는 일 |
| 프레임 | 8구간 가운데 직전 장면(#323 규칙), 가로 512, JPEG, `-threads 1`. 20초 이상이면 패킷 시각을 읽어 지점 이동(앞 키프레임부터 그 장면까지 풂)과 전체 디코딩 중 싼 쪽 | **가장 큰 몫.** 인스타 키프레임은 5초 간격이라 장면 하나에 최대 150장을 푼다 |
| 이미지 처리 | OCR·리사이즈 없음(줄이기는 ffmpeg `scale`가 함) | 해당 없음 |
| Gemini 요청 준비 | 파일 base64 + JSON | Python CPU 0.2초 안 — 해당 없음 |

## 2. 후보 비교

| 안 | 근거 | 예상 CPU 절감 | 정확도 위험 | 판단 |
|---|---|---|---|---|
| **A. 구간 안 키프레임 쓰기**(섞은 방식) | 구간 [k·간격, (k+1)·간격) 안에 키프레임이 있으면 가운데에 가장 가까운 키프레임 한 장만 푼다(키프레임만 푸는 ffmpeg 한 번). 없는 구간은 #323 지점 이동 그대로. 비용 규칙으로 이득 있을 때만 | 20초 이상 영상의 프레임 단계 **−69~−87%**(로컬) | 장면 수(8)·구간·크기는 같고 **시각만 구간 안에서 최대 구간 절반 이동**(로컬 최대 2.4초). 키프레임 없는 구간은 바이트가 같다 | **고름** |
| **B. AAC 그대로 옮기기** | 소리가 AAC이고 원본 크기 ≤ 4MiB면 `-c:a copy -f adts`. 아니면 예전 mp3 | 소리 단계 **−45~−66%**(로컬, ffprobe 포함) | 형식이 mp3 64k 모노 16kHz → AAC 원본(보통 128k 스테레오 44.1kHz). Gemini는 소리를 길이로 센다(초당 32토큰) — 토큰 수 같음, 정보는 원본이 더 많음. 요청이 커짐(4MiB 상한) | **고름** |
| C. h264 형식 우선(`-S …,vcodec:h264`) | vp9 대신 h264를 받으면 디코딩이 쌀 수도 | 재지 않음. A 적용 뒤에는 vp9도 키프레임만 풀어 남는 몫이 작다 | 다른 인코딩이라 픽셀이 바뀜 | 버림 |
| D. 키프레임만(구간 무시) | 모든 장면을 키프레임으로 | 짧은 영상까지 큼 | 17초 영상은 키프레임 4개 → **8장이 4장**으로 줄어 구간이 빔 | 버림(A가 구간을 지키는 형태) |
| E. 같은 프레임 중복 제거 | Gemini 입력을 줄임 | ffmpeg CPU는 그대로(이미 푼 뒤), 비교 계산이 더해짐 | 장면 수가 바뀜 | 버림(목표가 CPU) |
| F. 짧은 영상(20초 미만)에도 A | 17초·키프레임 5초면 키프레임 구간 4개 | 계산상 디코딩 장면 비율 0.71 → 비용 규칙(0.7 미만)에 안 걸림 | – | 버림(이득 없음) |
| G. yt-dlp 켜기 비용(pip 설치) | 운영은 압축 파일을 풀어 0.6~0.75초 | 코드 밖(서버 설치) | 없음 | 이번 범위 밖 |

### A의 세부 — 코덱마다 "키프레임만 풀기" 방법이 다르다(로컬에서 확인)

| 코덱 | `-skip_frame nokey`(디코더) | `-discard nokey`(읽기 단계) |
|---|---|---|
| h264 | 맞음, 프레임 CPU 1441→380ms | **장면이 빠짐**(7장 중 1장) + JPEG 인코더 오류 |
| vp9 | **무시됨** — 모든 장면을 풀어 1432→1625ms로 오히려 늘었다 | 맞음, 1432→449ms |

그래서 `KEYFRAME_ONLY_INPUT = {"h264": -skip_frame, "vp9": -discard}`만 쓰고, 재 보지 않은 코덱(av1·hevc 등)은 예전 방식 그대로다.
코덱 이름은 이미 돌던 패킷 시각 ffprobe에서 같이 읽는다(프로세스 추가 없음). 키프레임 실행이 실패하거나 장 수가 모자라면 #323 방식으로 다시 뽑는다.

## 3. 바꾼 것

- `pipeline-test/frames.py`: `_keyframe_slots`·`_mixed_plan`·`_extract_mixed`·`_keyframe_command`·`_probe_packets`, `_seek_commands(slots=)`(출력 번호만 구간대로).
  끄기 `PIPELINE_FRAME_KEYFRAMES=0`. 키프레임 고르기는 `-copyts` + `select='lt(abs(t-…),0.001)+…'`로 ffprobe 시각 그대로.
- `pipeline-test/run_pipeline.py`: `audio_stream`(코덱·비트레이트·길이를 ffprobe 한 번에 — 예전 소리 유무 확인을 대신함), `audio_command`·`extract_audio_for_gemini`(옮기기 실패 시 mp3).
  끄기 `PIPELINE_AUDIO_COPY=0`. `extract_audio`(늘 mp3)·`has_audio_stream`은 평가·측정 스크립트용으로 남김.
- `pipeline-test/extract_places.py`: `.aac`는 `audio/aac`로 보냄(확장자 표는 OS마다 다름 — 윈도는 `audio/vnd.dlna.adts`). mp3는 예전 그대로.
- 앱 `PipelineStageMetrics.recordResources`: `Python 자원` 로그 끝에 **`단계 CPU download …ms · audio …ms · frames …ms · gemini …ms`**(Python + 그 단계의 자식). 지표는 늘리지 않음.
  T83 원자료에서 단계 CPU를 못 나눈 것을 다음 측정부터 나눌 수 있게 한다.

## 4. 시험

- 파이썬(WSL Ubuntu, Python 3, ffmpeg 8.0.1): `cd pipeline-test && python3 -m unittest test_audio test_frames test_unavailable test_youtube_context test_download test_extraction_robustness test_place_content test_token_detail test_stage_timer test_worker_resources test_gemini_retry test_extraction_trace test_youtube_title test_post_images test_review_place test_destination_name_guard` → **141개 통과**(새 시험 포함). `test_frames`는 윈도 ffmpeg 9.0.2에서도 통과(23개).
  - 새 `test_frames`: 구간 나누기·경계·같은 거리·시작 시각 0 아님, 비용(섞은 방식이 지점 이동의 1/3 미만), 이득 없으면 안 섞음, 끄기, 코덱 표(av1·코덱 모름이면 안 씀), ffprobe 한 번에 코덱까지, 명령 모양(h264·vp9).
  - **바이트 동일성 고정**: 키프레임 없는 구간 사진은 예전 지점 이동과 **파일 바이트가 같다**(실제 ffmpeg, 40초·키프레임 6초 영상). 키프레임 구간은 같은 시각을 정확히 뽑은 사진과 PSNR > 35dB(h264, vp9 각각 — 되돌아가기(폴백)였다면 시각이 달라 실패).
  - 새 `test_audio`: ffprobe 한 번에 코덱·비트레이트·길이, AAC면 `-c:a copy -f adts`, opus·큰 파일·비트레이트/길이 모름·끄기면 예전 mp3 명령과 같음, 옮기기 실패 시 mp3, `audio/aac`, 실제 ffmpeg로 **소리 패킷 크기 = 원본 + ADTS 머리 7바이트**(다시 인코딩 안 함).
  - 변형 검사(모두 되돌림): 구간 경계 `<` → `<=` → 5개 실패 / 소리 `copy` → `aac`(다시 인코딩) → 2개 실패.
- 자바: `PipelineStageMetricsTest`에 단계 CPU 줄 시험 1개(8개 통과). 자식 CPU를 빼는 변형 → 1개 실패, 되돌림. `./gradlew build` 통과(윈도, exit 0).

## 5. 로컬 측정 (opt-in, 외부 호출 0)

도구 `bench_cpu.py` — 합성 영상(ffmpeg lavfi: testsrc2+잡음, 30fps, **키프레임 5초 고정**, AAC 128k 스테레오)을 만들고 같은 영상에서 전·후를 번갈아
워밍업 1 + 5회, 자식 CPU(`RUSAGE_CHILDREN`) 중앙값. 전 = 두 끄기 값(T87 전과 같은 명령). WSL2(x86_64), ffmpeg 8.0.1. 원본 `raw/local-wsl.json`.

| 영상 | 전 방식 | 후 | 키프레임 구간 | 최대 시각 이동 | 프레임 CPU 전→후 | 소리 CPU 전→후 | 합 전→후 |
|---|---|---|---|---|---|---|---|
| h264 540 17초 | 전체 디코딩 | 그대로(20초 미만) | – | – | 820 → 812ms | 130 → 72ms | 951 → 884ms (**−7%**) |
| h264 540 32초 | 전체 디코딩 | 섞음 | 7/8 | 1.97초 | 1441 → 380ms | 183 → 76ms | 1623 → 456ms (**−72%**) |
| h264 720 46초 | 지점 이동 | 섞음 | 8/8 | 2.37초 | 2168 → 288ms | 240 → 93ms | 2411 → 381ms (**−84%**) |
| vp9 720 32초 | 전체 디코딩 | 섞음 | 7/8 | 1.97초 | 1432 → 449ms | 217 → 109ms | 1649 → 559ms (**−66%**) |
| vp9 540 60초 | 지점 이동 | 섞음 | 8/8 | 1.27초 | 1212 → 239ms | 301 → 102ms | 1506 → 337ms (**−78%**) |

- 소리 CPU에는 ffprobe 1회가 들어 있다(전·후 같음).
- **분석 1건 전체로 옮기면(추정)**: yt-dlp(운영 약 4초)는 그대로다. 운영 #350 숫자에 로컬 비율을 곱하면 32초 vp9 720: 15.4 → 약 8.0초(**약 −48%**),
  17초 540: 약 9.2 → 8.7초(**약 −5%**). **20초 미만 릴스는 목표(−30%)에 못 미친다** — 실제 릴스 길이 분포에 따라 평균이 정해진다. 맥 Docker 측정(7절)으로 확인한다.
- 합성 영상이라 실제 릴스와 비트레이트·장면이 다르다. 비율만 쓴다.

## 6. 정확도 영향과 평가 계획

**Gemini 입력이 바뀐다** — 둘 다 평가가 필요하다.
- 프레임: 섞은 방식이 쓰인 영상(20초 이상, h264·vp9, 이득 있을 때)에서 키프레임 구간 사진의 **시각**이 바뀐다(같은 구간 안, 최대 구간 절반 = 길이/16). 장 수 8·가로 512·JPEG 설정은 같고, 키프레임 없는 구간은 바이트가 같다(시험으로 고정).
  위험: 화면 자막이 구간 중간에 나타났다 사라지면 놓칠 수 있다. 반대로 키프레임은 화질이 가장 좋은 장면이다.
- 소리: AAC 원본(더 많은 정보)으로 바뀐다. 위험은 낮게 보지만 형식이 달라 확인한다.

**평가 방법**(`eval_ab.py`, 작업자는 실행하지 않음 — 사용자 승인 뒤 매니저):
- 영상: #350 평가와 같은 **인스타 릴스 8개(19~26번, 정답 13곳)** — `--only 19,20,21,22,23,24,25,26`. 같은 세트라 #350 결과(12/13)와도 비교된다.
- 실행: 영상마다 전(끄기 두 개)·후(기본) 각 1회, ABBA 순서, 실행 사이 20초. **파이프라인 16회 × Gemini 약 2회(수집·거르기) = 약 32회**(+ 과부하 재시도, `--max-runs 16`으로 실행 수 상한).
- 비교 기준(미리 정함):
  1. 맞힌 정답 수: **후 ≥ 전**(전체 합).
  2. 영상별로 후가 전보다 적게 맞힌 영상(`afterLost`)이 있으면, 그 영상만 전·후 각 1회 더(영상당 Gemini 약 4회, 최대 3개 영상 = 약 12회) — Gemini 응답 흔들림(#350에서 25번이 1회씩이라 단정 못 함)을 가린다. 두 번 다 후가 적으면 **실패**.
  3. 결과의 `frameMode.mixed`로 **입력이 실제로 바뀐 영상만** 따로 센다. 8개 중 섞은 방식이 2개 미만이면 평가 세트에서 20초 이상 릴스를 더 골라 같은 방식으로 추가(최대 4개 영상, Gemini 약 16회).
  - 최대 사용: 32 + 12 + 16 = **약 60회**(Gemini 무료 하루 한도와 운영 공유 — QA·다른 측정과 겹치지 않게).
- 실패하면: 소리(B)와 프레임(A)을 각각 끄고(`PIPELINE_AUDIO_COPY=0` 또는 `PIPELINE_FRAME_KEYFRAMES=0`) 어느 쪽 때문인지 같은 방식으로 나눠 본다.

### 6-1. 결과 — **통과** (2026-12-12 23시대, 맥, 매니저 실행)

`python3 eval_ab.py --only 19,20,21,22,23,24,25,26 --max-runs 16` — 파이프라인 16회(영상 8 × 전·후 1회, ABBA 순서), 오류 0.
원본 `raw/eval-ab.json`(영상별 장소·단계 시간·단계 CPU·`frameMode`·소리 파일), 실행 로그 `raw/eval-ab.log`(키·토큰 없음 확인).

| 영상 | 정답 | 전 맞힘 | 후 맞힘 | 후 섞은 방식(`mixed`) | 키프레임 구간 | 소리 전 → 후 | 참고: 프레임+소리 자식 CPU 전 → 후(ms) |
|---|---|---|---|---|---|---|---|
| 19 DEUGXhcSmfA | 1 | 1 | 1 | 아니오 | – | mp3 → aac | 447 → 412 |
| 20 DHyL4IITv4q | 1 | 1 | 1 | **예** | 8/8 | mp3 → aac | 391 → 92 |
| 21 C8rEkjCyMG9 | 1 | 1 | 1 | **예** | 5/8 | 소리 없음 | 771 → 399 |
| 22 DWksnFLCR_J | 4 | 4 | 4 | 아니오 | – | mp3 → aac | 272 → 211 |
| 23 DGnDPoIycOI | 3 | 3 | 3 | 아니오 | – | mp3 → aac | 286 → 248 |
| 24 DUX2qkMEQAQ | 1 | 1 | 1 | **예** | 8/8 | mp3 → aac | 1292 → 198 |
| 25 DUSQvwkATzB | 1 | 0 | 0 | **예** | 7/8 | mp3 → aac | 1073 → 272 |
| 26 DX-rrm8BHCr | 1 | 1 | 1 | **예** | 8/8 | mp3 → aac | 1278 → 179 |
| **합** | **13** | **12** | **12** | 5개 | | 7개 aac | |

판정(위 기준):
1. 맞힌 정답 수 후 12 ≥ 전 12 — **통과**.
2. `afterLost` 없음(후가 전보다 적게 맞힌 영상 0) — 재실행 불필요.
3. 섞은 방식이 쓰인 영상 5개(20·21·24·25·26, 2개 이상) — 추가 영상 불필요. 이 5개에서도 전·후 맞힘이 같다(4/5 = 4/5).
- 25번은 전·후 모두 0/1(#350과 같음 — 전 "해운대 바다김밥", 후 "해운대"). 입력이 바뀌기 전부터 못 맞히던 영상이라 변경 탓으로 보지 않는다.
- 21번은 전 "솔내음한정식해운대점", 후 "솔내음한정식"으로 둘 다 맞힘(지점 이름 차이).
- 쓴 Gemini: 파이프라인 16회분(영상당 수집·거르기 약 2회 = 약 32회, 추정 — 평가 도구는 호출 수를 세지 않는다). 재실행·추가가 없어 계획 최대 60회 중 나머지는 쓰지 않았다.
- 참고 열(CPU)은 **맥 로컬(컨테이너·CPU 제한 없음), 1회씩**이라 판정에 쓰지 않는다. 실제 릴스에서도 방향은 같다:
  섞은 방식 5개 합 4805 → 1140ms(**−76%**), 안 섞인 3개(19·22·23, 소리만 바뀜) 1005 → 871ms(−13%). 0.125 CPU 조건의 숫자는 7절에서 잰다.

## 7. 맥 Docker 측정 계획 (T83 복제 재사용, Gemini 회수)

- 조건: T83 `reproduce/`(0.125 CPU, 운영 JVM 옵션, 실제 yt-dlp·ffmpeg·Gemini, 관문이 Gemini를 셈). 회차마다 JVM·DB 새로(같은 영상 7일 재사용 [ADR 0067](../../adr/0067-shared-video-analysis-reuse.md)이 두 번째 분석을 건너뛰지 않게).
- 전/후는 **같은 JAR·같은 이미지**에서 환경 값만: 전 `PIPELINE_FRAME_KEYFRAMES=0`·`PIPELINE_AUDIO_COPY=0`, 후 둘 다 `1`(기본).
  - 07 `compose.yml` 앱 환경에 두 이름을 더했다(기본 1). 앱이 띄우는 파이썬이 이 값을 물려받는 것은 코드로 확인했다:
    compose 환경 → `app_entry.sh`(`exec python3 thp_off_exec.py java …`, `os.execvp`라 환경 그대로) → JVM → `PipelineRunner.runProcess`의
    `ProcessBuilder`(환경은 부모 복사본에 `GEMINI_API_KEY`만 `put`, 지우지 않음) → `run_pipeline.py`·`frames.py`가 `os.environ`에서 읽음.
  - **JAR는 이 브랜치 커밋으로 빌드**한다(main JAR에는 `단계 CPU` 로그가 없다 — `PipelineStageMetrics` 변경이 T87). 파이썬은 JAR와 상관없이 컨테이너에 마운트한 작업 폴더의 `pipeline-test`를 쓴다.
    같은 JAR를 `--jar before=<JAR> --jar after=<JAR>`로 두 이름에 넘기면 `run_t83.py`가 이름별로 복사하고, `boot()`가 회차 이름의 `app_env_by_jar` 값을 넣는다(T83 ABBA 2차와 같은 방식).
- 단계(이번에는 (1)만): **조용한 단계** `u0-a3-p0` — 사용자 0·분석 3·사진 0, ABBA 4회 → 분석 12건. 계획 `plans/abba-t87-quiet.json`.
  - 영상은 계획의 `urls`(새 키, 없으면 예전처럼 `urls.txt` 차례 — `t83_safety.plan_urls`): 20초 미만 `DQRNtv2kvpJ`(17초 vp9 540, #350), 20초 이상 `DX-rrm8BHCr`(46초 h264)·`DUX2qkMEQAQ` — 20초 이상 둘은 6-1에서 **실제로 섞은 방식(키프레임 구간 8/8)이 쓰인 영상**만 골랐다.
  - 사용자 0: `t83.js`의 `constant-vus`는 0 VU를 받지 않아, 사용자·사진이 모두 0이면 요청 없이 기다리는 1 VU(`idle`)만 둔다(조회 수 0).
  - 새 로그 `단계 CPU`로 download·audio·frames를 나눠 전/후 비교. (2) 한계 단계(`u100-a3-p2`)는 이번에 넣지 않는다.
- Gemini: 분석 1건 약 2~3회(자동 초안 끔) → 12건 × 2~3 = **약 24~36회**. 관문 단계 몫 = 분석 수 × 5 → 회차당 15.
  관문 장부는 이 단계 전용(`09-analysis-cpu/state/`, gitignore)이고 **전체 상한 42**(`run_t87.sh`가 `GEMINI_GLOBAL_CAP=42`, 앞 3회차가 27회 이하면 4회차 몫 15가 남는다).
  T83 장부(`07…/state/ledger.json`, 누적 100/120)와 섞지 않는다.
- 판정(미리 정함): 20초 이상 영상의 자식 CPU 중앙값이 **−30% 이상**이고 20초 미만 영상이 나빠지지 않으면 유지. 오류·폴백 로그(`키프레임 추출 … 예전 방식으로`, `소리 그대로 옮기기 실패`)가 나오면 원인부터 본다.

### 7-1. 실행 (매니저, 한국 시간 01~07시 — `run_t83.py`가 확인)

```bash
# 0) 비밀값 파일: 07/reproduce/secrets.env(gitignore)가 이 작업 폴더에 없으면 경로를 준다
export T83_SECRETS_FILE=<GEMINI_API_KEY·KAKAO_REST_API_KEY가 든 secrets.env 경로>
# 1) JAR(이 브랜치 커밋) → docs/memory-diet/09-analysis-cpu/state/jars/t87.jar
bash docs/memory-diet/09-analysis-cpu/run_t87.sh build-jar <T87 커밋>
bash docs/memory-diet/09-analysis-cpu/run_t87.sh preflight
# 2) ABBA 4회(회차마다 기동 약 4분 + 분석 3건, 최대 20분 + 쉬기 60초)
bash docs/memory-diet/09-analysis-cpu/run_t87.sh abba docs/memory-diet/09-analysis-cpu/state/jars/t87.jar abba-mac
# 3) 표: run_t83 요약(summary.md) + 회차·영상별 단계 CPU와 전/후 중앙값(raw/abba-mac/t87-cpu.md)
bash docs/memory-diet/09-analysis-cpu/run_t87.sh report abba-mac
```

`report_t87.py`는 `results.json`(회차·작업 id·영상)과 `app-<회차>.log`의 `ProcessingJob <id> Python 자원: … 자식 CPU … 단계 CPU …`를 묶고, 폴백 로그 줄 수를 회차마다 센다(시험 `test_report_t87.py`).

## 8. 남은 것

- 정확도 평가(6절) 통과 → 맥 Docker 측정(7절, 준비 끝·실행 전) → 운영 반영은 별도 승인.
- 20초 미만 릴스는 소리만 줄었다. 그쪽 CPU를 더 줄이려면 yt-dlp(켜기·병합)나 짧은 영상 전체 디코딩을 다시 봐야 한다.
- av1·hevc 영상은 재 보지 않아 예전 방식이다. 운영에서 그런 형식이 보이면 같은 시험(키프레임 구간 PSNR·장 수)으로 표에 더한다.

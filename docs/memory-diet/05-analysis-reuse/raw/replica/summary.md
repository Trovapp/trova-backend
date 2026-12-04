# 5단계 복제 요약(자동 생성, 윈도우 Docker Desktop 로컬 복제 — 운영 숫자 아님, 맥 4단계와 직접 비교하지 않음)

각 칸 before는 회차 1 / 4, after는 회차 2 / 3(ABBA).

| 경우 | 쪽 | 작업 | 상태 | 파이썬 실행 | 합류 | 재사용 | 공유 202·200·5xx·없음 | 모두 끝(초) | 작업 최장(초) | 파이썬 동시 최대 | 파이썬 RSS 합 최대(MiB) | 컨테이너 최대(MiB) | java RSS 최대(MiB) | OOM | 한도 차감(사용자별) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| dup_many_users | before | 5 | {"DONE": 5} | 5 | 0 | 0 | 5·0·0·0 | 83 | 78 | 2 | 253 | 649 | 437 | False(0) | {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} |
| dup_many_users | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 1 / 0 | 4 / 0 | 4 / 0 | 5·0·0·0 / 5·0·0·0 | 28 / 28 | 27 / 26 | 1 / 1 | 126 / 126 | 561 / 560 | 442 / 440 | False(0) / False(0) | {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} / {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} |
| dup_many_users_late | before | 5 | {"DONE": 5} | 5 | 0 | 0 | 5·0·0·0 | 83 | 78 | 2 | 253 | 650 | 437 | False(0) | {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} |
| dup_many_users_late | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 0 / 0 | 3 / 0 | 5 / 0 | 5·0·0·0 / 5·0·0·0 | 6 / 6 | 1 / 1 | 0 / 0 | 0 / 0 | 446 / 446 | 437 / 440 | False(0) / False(0) | {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} / {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} |
| dup_same_user | before | 1 | {"DONE": 1} | 1 | 0 | 0 | 5·0·0·0 | 28 | 26 | 1 | 126 | 532 | 437 | False(0) | {"221": 1} |
| dup_same_user | after | 1 / 1 | {"DONE": 1} / {"DONE": 1} | 1 / 0 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 28 / 28 | 26 / 26 | 1 / 1 | 126 / 126 | 561 / 559 | 438 / 440 | False(0) / False(0) | {"221": 1} / {"221": 1} |
| a5 | before | 5 | {"DONE": 5} | 5 | 0 | 0 | 5·0·0·0 | 85 | 80 | 2 | 252 | 649 | 437 | False(0) | {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} |
| a5 | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 0 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 83 / 105 | 78 / 103 | 2 / 2 | 252 / 252 | 678 / 666 | 438 / 440 | False(0) / False(0) | {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} / {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} |
| mixed_a5_flow10 | before | 5 | {"DONE": 5} | 5 | 0 | 0 | 5·0·0·0 | 83 | 80 | 2 | 253 | 656 | 445 | False(0) | {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} |
| mixed_a5_flow10 | after | 5 | {"DONE": 5} | 5 | 0 | 0 | 5·0·0·0 | 110 | 106 | 2 | 252 | 680 | 443 | False(0) | {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} |

- 혼합 회차 1(before) 사용자 흐름 10명: 요청 431, 응답 없음 0, 5xx 0, 503 14, p95 1807ms
- 혼합 회차 2(after) 사용자 흐름 10명: 요청 413, 응답 없음 2, 5xx 0, 503 20, p95 1998ms

- 회차 1(before) dup_many_users: 작업별 장소 수 {'8': 4, '9': 4, '10': 4, '11': 4, '12': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None
- 회차 1(before) dup_many_users_late: 작업별 장소 수 {'13': 4, '14': 4, '15': 4, '16': 4, '17': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None
- 회차 2(after) dup_many_users: 작업별 장소 수 {'8': 4, '9': 4, '10': 4, '11': 4, '12': 4}, 재사용 원본 {'8': '-', '9': '8', '10': '8', '11': '8', '12': '8'}, video_analysis_results 8행, 서버 5xx None
- 회차 2(after) dup_many_users_late: 작업별 장소 수 {'13': 4, '14': 4, '15': 4, '16': 4, '17': 4}, 재사용 원본 {'13': '8', '14': '8', '15': '8', '16': '8', '17': '8'}, video_analysis_results 8행, 서버 5xx None
- 회차 3(after) dup_many_users: 작업별 장소 수 {'8': 4, '9': 4, '10': 4, '11': 4, '12': 4}, 재사용 원본 {'8': '-', '9': '8', '10': '8', '11': '8', '12': '8'}, video_analysis_results 8행, 서버 5xx None
- 회차 3(after) dup_many_users_late: 작업별 장소 수 {'13': 4, '14': 4, '15': 4, '16': 4, '17': 4}, 재사용 원본 {'13': '8', '14': '8', '15': '8', '16': '8', '17': '8'}, video_analysis_results 8행, 서버 5xx None

- run-1-before: 16.8분, 멈춤 없음, 오류 없음, JAR before 33d59ded sha256:85d696d7bbb83909, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 1, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 14, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}
- run-2-after: 13.5분, 멈춤 없음, 오류 없음, JAR after b51fc97a sha256:40fbd0b301f925f6, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 1, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 20, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}
- run-3-after: 0.0분, 멈춤 없음, 오류 없음, JAR None, 로그 None, 앱 로그 None

호스트(윈도우 전체) CPU 10초 평균·에뮬레이터 프로세스 수, 회차 시작·끝:

- run-1-before-start: CPU 14.0%, 에뮬레이터 4개
- run-1-before-end: CPU 14.4%, 에뮬레이터 4개
- run-2-after-start: CPU 14.0%, 에뮬레이터 4개
- run-2-after-end: CPU 12.6%, 에뮬레이터 4개
- run-3-after-start: CPU 12.8%, 에뮬레이터 4개

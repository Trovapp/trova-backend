# 5단계 복제 요약(자동 생성, 윈도우 Docker Desktop 로컬 복제 — 운영 숫자 아님, 맥 4단계와 직접 비교하지 않음)

각 칸 before는 회차 1 / 4, after는 회차 2 / 3(ABBA).

| 경우 | 쪽 | 작업 | 상태 | 파이썬 실행 | 합류 | 재사용 | 공유 202·200·5xx·없음 | 모두 끝(초) | 작업 최장(초) | 파이썬 동시 최대 | 파이썬 RSS 합 최대(MiB) | 컨테이너 최대(MiB) | java RSS 최대(MiB) | OOM | 한도 차감(사용자별) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| dup_many_users | before | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 82 / 83 | 78 / 78 | 2 / 2 | 252 / 252 | 668 / 650 | 443 / 437 | False(0) / False(0) | {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} / {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} |
| dup_many_users | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 1 / 1 | 4 / 4 | 4 / 4 | 5·0·0·0 / 5·0·0·0 | 28 / 27 | 27 / 27 | 1 / 1 | 126 / 126 | 537 / 536 | 442 / 441 | False(0) / False(0) | {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} / {"231": 1, "232": 1, "233": 1, "234": 1, "235": 1} |
| dup_many_users_late | before | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 82 / 83 | 78 / 78 | 2 / 2 | 253 / 253 | 668 / 649 | 444 / 437 | False(0) / False(0) | {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} / {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} |
| dup_many_users_late | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 0 / 0 | 3 / 4 | 5 / 5 | 5·0·0·0 / 5·0·0·0 | 6 / 6 | 1 / 1 | 0 / 0 | 0 / 0 | 422 / 422 | 442 / 441 | False(0) / False(0) | {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} / {"251": 1, "252": 1, "253": 1, "254": 1, "255": 1} |
| dup_same_user | before | 1 / 1 | {"DONE": 1} / {"DONE": 1} | 1 / 1 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 27 / 28 | 26 / 26 | 1 / 1 | 126 / 126 | 551 / 531 | 442 / 436 | False(0) / False(0) | {"221": 1} / {"221": 1} |
| dup_same_user | after | 1 / 1 | {"DONE": 1} / {"DONE": 1} | 1 / 1 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 28 / 28 | 26 / 26 | 1 / 1 | 126 / 126 | 538 / 537 | 442 / 441 | False(0) / False(0) | {"221": 1} / {"221": 1} |
| a5 | before | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 83 / 105 | 78 / 103 | 2 / 2 | 252 / 253 | 668 / 648 | 442 / 436 | False(0) / False(0) | {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} / {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} |
| a5 | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 105 / 104 | 103 / 103 | 2 / 2 | 252 / 252 | 652 / 651 | 442 / 441 | False(0) / False(0) | {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} / {"207": 1, "208": 1, "209": 1, "210": 1, "211": 1} |
| mixed_a5_flow10 | before | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 88 / 82 | 82 / 82 | 2 / 2 | 253 / 252 | 675 / 657 | 448 / 445 | False(0) / False(0) | {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} / {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} |
| mixed_a5_flow10 | after | 5 / 5 | {"DONE": 5} / {"DONE": 5} | 5 / 5 | 0 / 0 | 0 / 0 | 5·0·0·0 / 5·0·0·0 | 110 / 83 | 106 / 81 | 2 / 2 | 252 / 253 | 654 / 659 | 448 / 446 | False(0) / False(0) | {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} / {"241": 1, "242": 1, "243": 1, "244": 1, "245": 1} |

- 혼합 회차 1(before) 사용자 흐름 10명: 요청 417, 응답 없음 1, 5xx 0, 503 17, p95 1652ms
- 혼합 회차 2(after) 사용자 흐름 10명: 요청 406, 응답 없음 1, 5xx 0, 503 14, p95 2140ms
- 혼합 회차 3(after) 사용자 흐름 10명: 요청 384, 응답 없음 0, 5xx 0, 503 14, p95 1941ms
- 혼합 회차 4(before) 사용자 흐름 10명: 요청 414, 응답 없음 1, 5xx 0, 503 15, p95 1936ms

- 회차 1(before) dup_many_users: 작업별 장소 수 {'9': 4, '10': 4, '11': 4, '12': 4, '13': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None
- 회차 1(before) dup_many_users_late: 작업별 장소 수 {'14': 4, '15': 4, '16': 4, '17': 4, '18': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None
- 회차 2(after) dup_many_users: 작업별 장소 수 {'8': 4, '9': 4, '10': 4, '11': 4, '12': 4}, 재사용 원본 {'8': '10', '9': '10', '10': '-', '11': '10', '12': '10'}, video_analysis_results 8행, 서버 5xx None
- 회차 2(after) dup_many_users_late: 작업별 장소 수 {'13': 4, '14': 4, '15': 4, '16': 4, '17': 4}, 재사용 원본 {'13': '10', '14': '10', '15': '10', '16': '10', '17': '10'}, video_analysis_results 8행, 서버 5xx None
- 회차 3(after) dup_many_users: 작업별 장소 수 {'9': 4, '10': 4, '11': 4, '12': 4, '13': 4}, 재사용 원본 {'9': '-', '10': '9', '11': '9', '12': '9', '13': '9'}, video_analysis_results 9행, 서버 5xx None
- 회차 3(after) dup_many_users_late: 작업별 장소 수 {'14': 4, '15': 4, '16': 4, '17': 4, '18': 4}, 재사용 원본 {'14': '9', '15': '9', '16': '9', '17': '9', '18': '9'}, video_analysis_results 9행, 서버 5xx None
- 회차 4(before) dup_many_users: 작업별 장소 수 {'8': 4, '9': 4, '10': 4, '11': 4, '12': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None
- 회차 4(before) dup_many_users_late: 작업별 장소 수 {'13': 4, '14': 4, '15': 4, '16': 4, '17': 4}, 재사용 원본 None, video_analysis_results None행, 서버 5xx None

- run-1-before: 15.6분, 멈춤 없음, 오류 없음, JAR before 33d59ded sha256:4e308765a1e38864, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 2, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 17, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}
- run-2-after: 13.7분, 멈춤 없음, 오류 없음, JAR after b51fc97a sha256:160e82133b413939, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 2, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 14, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}
- run-3-after: 13.8분, 멈춤 없음, 오류 없음, JAR after b51fc97a sha256:160e82133b413939, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 2, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 14, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}
- run-4-before: 16.1분, 멈춤 없음, 오류 없음, JAR before 33d59ded sha256:4e308765a1e38864, 로그 {'duplicate_skip': 0, 'kafka_fallback': 0, 'download_slot_wait': 3, 'pipeline_timeout': 0, 'pipeline_fail': 0, 'conflict_409_log': 0}, 앱 로그 {'OutOfMemoryError': 0, 'Terminating due to': 0, 'Connection is not available': 0, 'TaskRejectedException': 0, 'RejectedExecutionException': 0, 'AsyncRequestTimeoutException': 0, 'SocketTimeoutException': 0, 'API 오류 status=5': 15, 'HikariPool': 4, 'Killed': 0, 'CodeCache is full': 0, 'Metaspace': 1, 'thp_off_exec': 1, 'Picked up JDK_JAVA_OPTIONS': 1}

호스트(윈도우 전체) CPU 10초 평균·에뮬레이터 프로세스 수, 회차 시작·끝:

- run-1-before-start: CPU 6.2%, 에뮬레이터 0개
- run-1-before-end: CPU 6.9%, 에뮬레이터 0개
- run-2-after-start: CPU 3.9%, 에뮬레이터 0개
- run-2-after-end: CPU 8.8%, 에뮬레이터 0개
- run-3-after-start: CPU 4.9%, 에뮬레이터 0개
- run-3-after-end: CPU 11.6%, 에뮬레이터 0개
- run-4-before-start: CPU 4.8%, 에뮬레이터 0개
- run-4-before-end: CPU 6.8%, 에뮬레이터 0개

# 10단계 요약 — raw/replica

자동 생성(report_capacity.py). 판정은 run_capacity.py가 단계마다 내린 값 그대로.

## 회차별 버틴 최대 사용자

| 회차 | 쪽 | JAR | 버틴 최대(명) | 첫 실패 단계 | 실패 이유 | 걸린 분 |
|---|---|---|---|---|---|---|
| run-1-before | 전 | before 3563c703 sha256:6ad40848ce516fd5 | **0** | 10 | 응답 없음 36/379건(9.5%) | 9.7 |
| run-2-after | 후 | after ffcd1fa5 sha256:e9148ab44c9237bb | **100** | - | - | 27.7 |
| run-3-after | 후 | after ffcd1fa5 sha256:e9148ab44c9237bb | **100** | - | - | 27.7 |
| run-4-before | 전 | before 3563c703 sha256:6ad40848ce516fd5 | **0** | 10 | 응답 없음 34/374건(9.1%) | 9.7 |

## 단계별

| 회차 | 사용자 | 분석 | 판정 | 요청 | 성공 | 503 | 응답 없음(비율) | 5xx | p95 초 | 사진 503·응답 없음 | 작업 | 컨테이너 최대 MiB | cgroup 남은 최저 MiB | GC 최대 초 | Full GC | Hikari 대기 최대 | 앱·OOM | 호스트 남은 MB |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| run-1-before | 10 | 1 | 실패 | 379 | 343 | 0 | 36 (9.50%) | 0 | 11.9 | 0·30 | {'DONE': 1} | 602 | 162 | 3.099 | 20 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6330 |
| run-2-after | 10 | 1 | 통과 | 648 | 599 | 49 | 0 (0.00%) | 0 | 2.5 | 49·0 | {'DONE': 1} | 539 | 225 | 0.194 | 0 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 5913 |
| run-2-after | 20 | 2 | 통과 | 1,277 | 1,201 | 76 | 0 (0.00%) | 0 | 2.3 | 76·0 | {'DONE': 2} | 661 | 103 | 2.869 | 1 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 5516 |
| run-2-after | 30 | 3 | 통과 | 1,926 | 1,827 | 99 | 0 (0.00%) | 0 | 2.2 | 99·0 | {'DONE': 3} | 676 | 88 | 2.508 | 1 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 5823 |
| run-2-after | 50 | 5 | 통과 | 2,172 | 1,920 | 251 | 1 (0.05%) | 0 | 10.8 | 150·0 | {'DONE': 5} | 686 | 78 | 3.405 | 17 | [{'labels': {}, 'value': 2.0}] | 살아 있음 | 5387 |
| run-2-after | 75 | 5 | 통과 | 3,264 | 1,845 | 1,416 | 3 (0.09%) | 0 | 13.1 | 132·0 | {'DONE': 5} | 722 | 42 | 3.512 | 22 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6001 |
| run-2-after | 100 | 5 | 통과 | 4,914 | 1,199 | 3,700 | 15 (0.31%) | 0 | 13.6 | 75·0 | {'DONE': 5} | 726 | 38 | 3.301 | 24 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 5989 |
| run-3-after | 10 | 1 | 통과 | 603 | 562 | 41 | 0 (0.00%) | 0 | 2.7 | 41·0 | {'DONE': 1} | 537 | 227 | 3.298 | 1 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6438 |
| run-3-after | 20 | 2 | 통과 | 1,258 | 1,197 | 61 | 0 (0.00%) | 0 | 2.3 | 61·0 | {'DONE': 2} | 552 | 212 | 0.201 | 0 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6469 |
| run-3-after | 30 | 3 | 통과 | 1,879 | 1,788 | 91 | 0 (0.00%) | 0 | 2.8 | 91·0 | {'DONE': 3} | 681 | 83 | 2.191 | 1 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6312 |
| run-3-after | 50 | 5 | 통과 | 1,963 | 1,654 | 305 | 4 (0.20%) | 0 | 13.0 | 103·0 | {'DONE': 5} | 723 | 41 | 3.206 | 19 | [{'labels': {}, 'value': 2.0}] | 살아 있음 | 6490 |
| run-3-after | 75 | 5 | 통과 | 3,290 | 1,453 | 1,834 | 3 (0.09%) | 0 | 14.1 | 97·0 | {'DONE': 5} | 736 | 28 | 4.307 | 22 | [{'labels': {}, 'value': 2.0}] | 살아 있음 | 6359 |
| run-3-after | 100 | 5 | 통과 | 4,687 | 1,136 | 3,521 | 30 (0.64%) | 0 | 15.2 | 72·14 | {'DONE': 5} | 743 | 21 | 3.6 | 26 | [{'labels': {}, 'value': 8.0}] | 살아 있음 | 6240 |
| run-4-before | 10 | 1 | 실패 | 374 | 340 | 0 | 34 (9.09%) | 0 | 16.1 | 0·27 | {'DONE': 1} | 610 | 154 | 3.596 | 17 | [{'labels': {}, 'value': 0.0}] | 살아 있음 | 6554 |

## 실패 단계 이유(원문)

- run-1-before 10명: 응답 없음 36/379건(9.5%)
- run-4-before 10명: 응답 없음 34/374건(9.1%)

## 503 거절 사유(앱 지표)

- run-1-before 10명: 입장 [], 사진 []
- run-2-after 10명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 50.43606979961222}]
- run-2-after 20명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 81.31519962249524}]
- run-2-after 30명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 106.16725648475823}]
- run-2-after 50명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 16.86087454097987}, {'labels': {'reason': 'wait_timeout'}, 'value': 89.57339599895556}], 사진 [{'labels': {'lane': 'photo'}, 'value': 159.2473458775687}]
- run-2-after 75명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 968.8046629737822}, {'labels': {'reason': 'wait_timeout'}, 'value': 480.99416976763916}], 사진 [{'labels': {'lane': 'photo'}, 'value': 141.81646283075355}]
- run-2-after 100명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 3102.009292077785}, {'labels': {'reason': 'wait_timeout'}, 'value': 909.3723057764153}], 사진 [{'labels': {'lane': 'photo'}, 'value': 73.12721525050291}]
- run-3-after 10명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 42.36513642197196}]
- run-3-after 20명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 63.91524632785938}]
- run-3-after 30명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 0.0}, {'labels': {'reason': 'wait_timeout'}, 'value': 0.0}], 사진 [{'labels': {'lane': 'photo'}, 'value': 90.9944392287138}]
- run-3-after 50명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 45.21412182994917}, {'labels': {'reason': 'wait_timeout'}, 'value': 178.8012999638899}], 사진 [{'labels': {'lane': 'photo'}, 'value': 113.7468403655454}]
- run-3-after 75명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 1237.139174685007}, {'labels': {'reason': 'wait_timeout'}, 'value': 643.4857003177708}], 사진 [{'labels': {'lane': 'photo'}, 'value': 92.08128708250928}]
- run-3-after 100명: 입장 [{'labels': {'reason': 'interrupted'}, 'value': 0.0}, {'labels': {'reason': 'queue_full'}, 'value': 3009.9814552198104}, {'labels': {'reason': 'wait_timeout'}, 'value': 874.5136540489437}], 사진 [{'labels': {'lane': 'photo'}, 'value': 87.45136540489437}]
- run-4-before 10명: 입장 [], 사진 []

## 가짜 외부 API 호출 수(회차 끝)

- run-1-before: {'png_bytes_full': 501395, 'png_bytes_thumb': 34593, 'google_places': 208, 'kakao_keyword': 35, 'kakao_image_search': 31, 'image_full': 217, 'gemini_generate': 19}
- run-2-after: {'png_bytes_full': 501395, 'png_bytes_thumb': 34593, 'google_places': 2416, 'kakao_keyword': 198, 'kakao_image_search': 113, 'image_full': 932, 'gemini_generate': 112}
- run-3-after: {'png_bytes_full': 501395, 'png_bytes_thumb': 34593, 'google_places': 2141, 'kakao_keyword': 197, 'kakao_image_search': 106, 'image_full': 882, 'gemini_generate': 105}
- run-4-before: {'png_bytes_full': 501395, 'png_bytes_thumb': 34593, 'google_places': 247, 'kakao_keyword': 36, 'kakao_image_search': 32, 'image_full': 220, 'gemini_generate': 23}

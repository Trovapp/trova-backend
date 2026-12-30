# #712 결과 요약(analyze_real.py가 만듦)

## M2 섞은 흐름, 고정 지연과 실제 분포

| 묶음 | 사용자 | 첫 시도 | 전체 p95 | 성공만 p95 | 503 % | 그 밖의 5xx % | DB 연결 평균 | DB 10/10 표본 % | 연결 얻기 ms | 입장 평균 | 입장 8/8 표본 % | 입장 대기 평균 | Full GC | GC 멈춤 % | 앱 CPU % |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| fixed-1 | 50 | 2908 | 623 | 616 | 0.0 | 0.0 | 3.7 | 3 | 3.9 | 1.8 | 1 | 0 | 6 | 1.3 | 21 |
| fixed-1 | 100 | 5694 | 736 | 735 | 0.04 | 0.0 | 6.5 | 27 | 14.3 | 4.5 | 28 | 1.1 | 128 | 15.0 | 40 |
| fixed-1 | 150 | 7672 | 1,911 | 1,916 | 3.18 | 0.0 | 9.9 | 92 | 58.5 | 8.0 | 97 | 31.6 | 263 | 32.2 | 63 |
| fixed-1 | 200 | 7978 | 5,612 | 6,166 | 44.05 | 0.0 | 10.0 | 97 | 146.7 | 8.0 | 100 | 95.6 | 397 | 49.8 | 76 |
| real-1 | 50 | 2887 | 570 | 564 | 0.1 | 0.0 | 3.6 | 1 | 5.0 | 1.7 | 3 | 0.1 | 7 | 1.4 | 21 |
| real-1 | 100 | 5693 | 737 | 713 | 0.23 | 0.0 | 7.4 | 39 | 18.5 | 5.0 | 34 | 1.4 | 132 | 16.1 | 42 |
| real-1 | 150 | 7323 | 2,671 | 2,682 | 3.36 | 0.0 | 9.6 | 85 | 63.0 | 7.9 | 96 | 45.1 | 277 | 35.0 | 66 |
| real-1 | 200 | 7551 | 5,914 | 6,549 | 43.44 | 0.0 | 9.8 | 93 | 150.4 | 8.0 | 100 | 95.6 | 398 | 50.8 | 77 |
| fixed-2 | 50 | 2917 | 626 | 618 | 0.07 | 0.0 | 3.3 | 3 | 3.6 | 1.8 | 3 | 0.0 | 6 | 1.3 | 22 |
| fixed-2 | 100 | 5631 | 746 | 725 | 0.18 | 0.0 | 7.1 | 39 | 15.0 | 4.7 | 25 | 1.4 | 130 | 15.8 | 40 |
| fixed-2 | 150 | 7436 | 2,202 | 2,216 | 3.98 | 0.0 | 9.8 | 92 | 60.4 | 7.9 | 97 | 40.7 | 277 | 35.0 | 67 |
| fixed-2 | 200 | 7879 | 5,640 | 6,323 | 42.75 | 0.0 | 10.0 | 100 | 141.9 | 8.0 | 100 | 95.5 | 401 | 51.7 | 79 |
| real-2 | 50 | 2911 | 555 | 520 | 0.48 | 0.0 | 3.2 | 4 | 4.1 | 1.7 | 1 | 0 | 4 | 1.1 | 19 |
| real-2 | 100 | 5682 | 752 | 731 | 0.19 | 0.0 | 7.6 | 50 | 16.8 | 4.6 | 24 | 1.7 | 132 | 16.1 | 43 |
| real-2 | 150 | 7417 | 2,796 | 2,808 | 4.3 | 0.0 | 9.7 | 91 | 66.4 | 8.0 | 99 | 47.7 | 279 | 35.1 | 67 |
| real-2 | 200 | 7923 | 5,573 | 5,974 | 43.08 | 0.0 | 9.9 | 97 | 140.9 | 8.0 | 100 | 95.9 | 382 | 49.3 | 76 |
| before-1 | 50 | 2903 | 560 | 544 | 0.34 | 0.0 | 3.4 | 7 | 5.1 | 1.9 | 4 | 0.0 | 5 | 1.1 | 20 |
| before-1 | 100 | 5745 | 731 | 714 | 0.26 | 0.0 | 7.6 | 49 | 16.1 | 5.0 | 32 | 1.9 | 129 | 15.2 | 39 |
| before-1 | 150 | 7512 | 2,499 | 2,507 | 3.79 | 0.0 | 9.9 | 92 | 55.4 | 8.0 | 100 | 44.8 | 275 | 33.9 | 65 |
| before-1 | 200 | 8032 | 5,310 | 5,692 | 43.61 | 0.0 | 10.0 | 99 | 119.1 | 8.0 | 100 | 96.7 | 370 | 46.3 | 73 |
| before-2 | 50 | 2911 | 549 | 530 | 0.21 | 0.0 | 3.6 | 4 | 4.1 | 2.1 | 7 | 0.2 | 7 | 1.4 | 21 |
| before-2 | 100 | 5662 | 822 | 813 | 0.12 | 0.0 | 7.8 | 54 | 21.3 | 5.3 | 35 | 1.9 | 131 | 16.2 | 43 |
| before-2 | 150 | 7308 | 2,416 | 2,426 | 3.2 | 0.0 | 9.8 | 89 | 58.1 | 8.0 | 100 | 45.3 | 251 | 32.0 | 64 |
| before-2 | 200 | 7800 | 5,880 | 6,195 | 42.31 | 0.0 | 10.0 | 97 | 135.9 | 8.0 | 100 | 96.8 | 368 | 48.1 | 74 |

## S1 사용자 100명 단계, 기능별(성공만 p50 / p95 ms, 503 %)

| 기능 | fixed-1 | real-1 | fixed-2 | real-2 |
|---|---|---|---|---|
| admin_read | 203 / 989, 0.0 | 254 / 963, 0.0 | 238 / 1,007, 0.0 | 242 / 1,111, 0.0 |
| bookmarks | 236 / 706, 0.0 | 296 / 745, 0.0 | 206 / 710, 0.0 | 203 / 612, 0.0 |
| chat | 197 / 14,216, 0.0 | 263 / 7,107, 0.0 | 201 / 14,482, 0.0 | 75 / 7,738, 0.0 |
| drafts | 172 / 945, 0.0 | 190 / 1,237, 0.0 | 191 / 686, 0.0 | 463 / 1,441, 0.0 |
| 대안 | 539 / 904, 0.0 | 501 / 711, 0.0 | 583 / 984, 0.0 | 531 / 1,141, 0.0 |
| 빈 시간 추천 | 856 / 1,702, 1.82 | 910 / 2,208, 1.96 | 813 / 1,860, 3.7 | 945 / 2,112, 6.9 |
| 홈 | 100 / 340, 0.0 | 114 / 400, 0.0 | 101 / 414, 0.0 | 108 / 396, 0.0 |
| 메모 | 190 / 377, 0.0 | 193 / 486, 0.0 | 192 / 656, 0.0 | 200 / 470, 0.0 |
| 순서 | 273 / 527, 0.0 | 300 / 588, 0.0 | 273 / 492, 0.0 | 274 / 542, 0.0 |
| 분석 진행 보기 | 50 / 219, 0.0 | 73 / 474, 0.0 | 63 / 346, 0.0 | 59 / 268, 0.0 |
| 장소 상세·사진 | 310 / 543, 0.0 | 320 / 606, 0.0 | 314 / 547, 0.0 | 323 / 562, 0.0 |
| 여행 보기 | 112 / 1,149, 0.07 | 152 / 1,201, 0.86 | 119 / 1,128, 0.58 | 119 / 1,276, 0.5 |
| places_edit | 241 / 397, 0.0 | 241 / 577, 0.0 | 239 / 473, 0.0 | 258 / 599, 0.0 |
| places_read | 246 / 578, 0.0 | 162 / 618, 0.0 | 206 / 484, 0.0 | 230 / 632, 0.0 |
| push_reg | 158 / 367, 0.0 | 315 / 746, 0.0 | 198 / 543, 0.0 | 176 / 822, 0.0 |
| replan | 115 / 304, 0.0 | 205 / 403, 0.0 | 184 / 399, 0.0 | 117 / 522, 0.0 |
| search | 994 / 8,111, 0.0 | 1,032 / 4,886, 0.0 | 778 / 8,303, 0.0 | 753 / 4,057, 0.0 |
| settings | - | 265 / 523, 0.0 | 262 / 520, 0.0 | 462 / 565, 0.0 |
| share | 223 / 629, 0.0 | 263 / 937, 0.0 | 252 / 605, 0.0 | 249 / 605, 0.0 |
| trip_edit | 307 / 530, 0.0 | 340 / 600, 0.0 | 348 / 529, 0.0 | 309 / 571, 0.0 |
| trip_place_edit | 315 / 481, 0.0 | 372 / 638, 0.0 | 346 / 775, 0.0 | 307 / 494, 0.0 |
| trip_share | 497 / 1,156, 0.0 | 472 / 1,106, 0.0 | 529 / 1,261, 0.0 | 429 / 1,138, 0.0 |
| video_plan | 371 / 554, 0.0 | 722 / 882, 0.0 | 810 / 942, 0.0 | 426 / 1,204, 0.0 |

느려지기 시작한 사용자 수: fixed-1 150, real-1 150, fixed-2 150, real-2 150, before-1 150, before-2 150

## 여행 쓰기 전후(#714): before-1·2 대 real-1·2

판정은 3절 기준: 두 쪽 회차 범위가 겹치지 않고 평균 차이가 회차 차이보다 클 때만 차이로 적는다.

### API별 성공만 p50 / p95 ms (before-1, before-2 → real-1, real-2)

| 사용자 | API | 성공 수(b1,b2,r1,r2) | p50 | p50 판정 | p95 | p95 판정 | 503 % |
|---|---|---|---|---|---|---|---|
| 50 | DELETE /api/trip-places/{id} | [6, 9, 12, 3] | ['273', '279'] → ['208', '207'] | 줄어듦 | ['309', '350'] → ['256', '212'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | DELETE /api/trips/{id} | [1, 2, 4, 4] | ['701', '699'] → ['380', '377'] | 줄어듦 | ['701', '723'] → ['397', '413'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | PATCH /api/trip-places/{id}/details | [98, 98, 89, 86] | ['242', '241'] → ['176', '176'] | 줄어듦 | ['353', '279'] → ['213', '210'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | PATCH /api/trip-places/{id}/order | [29, 34, 27, 23] | ['370', '370'] → ['274', '273'] | 줄어듦 | ['389', '413'] → ['334', '304'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | PATCH /api/trips/{id}/dates | [1, 2, 4, 4] | ['509', '560'] → ['287', '274'] | 줄어듦 | ['509', '707'] → ['457', '289'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | PATCH /api/trips/{id}/title | [1, 2, 4, 4] | ['309', '308'] → ['185', '176'] | 줄어듦 | ['309', '316'] → ['391', '180'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trip-places/insert | [2, 3, 4, 1] | ['407', '407'] → ['306', '310'] | 줄어듦 | ['412', '442'] → ['360', '310'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trip-places/{id}/replace | [2, 3, 4, 1] | ['380', '433'] → ['304', '316'] | 줄어듦 | ['405', '541'] → ['363', '316'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trips | [1, 2, 4, 4] | ['307', '277'] → ['238', '254'] | 줄어듦 | ['307', '282'] → ['264', '314'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trips/{tripId}/days/{day}/optimize-route | [1, 2, 4, 4] | ['408', '446'] → ['313', '334'] | 줄어듦 | ['408', '456'] → ['491', '353'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trips/{tripId}/days/{day}/places | [2, 3, 4, 1] | ['593', '597'] → ['454', '463'] | 줄어듦 | ['634', '598'] → ['520', '463'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trips/{tripId}/days/{day}/restore | [1, 2, 4, 4] | ['274', '275'] → ['184', '178'] | 줄어듦 | ['274', '286'] → ['209', '202'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 50 | POST /api/trips/{tripId}/days/{day}/video-places | [2, 3, 4, 1] | ['508', '508'] → ['375', '386'] | 줄어듦 | ['514', '524'] → ['385', '386'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | DELETE /api/trip-places/{id} | [8, 4, 14, 7] | ['274', '322'] → ['216', '230'] | 줄어듦 | ['414', '585'] → ['890', '444'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 100 | DELETE /api/trips/{id} | [6, 4, 5, 8] | ['822', '822'] → ['497', '433'] | 줄어듦 | ['1,084', '1,288'] → ['718', '600'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | PATCH /api/trip-places/{id}/details | [174, 171, 174, 180] | ['293', '322'] → ['193', '201'] | 줄어듦 | ['618', '644'] → ['486', '463'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | PATCH /api/trip-places/{id}/order | [53, 59, 57, 67] | ['390', '401'] → ['300', '274'] | 줄어듦 | ['678', '734'] → ['588', '542'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | PATCH /api/trips/{id}/dates | [6, 4, 4, 8] | ['714', '585'] → ['329', '296'] | 줄어듦 | ['984', '1,031'] → ['421', '528'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | PATCH /api/trips/{id}/title | [6, 4, 4, 8] | ['462', '497'] → ['177', '191'] | 줄어듦 | ['730', '723'] → ['436', '610'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trip-places/insert | [2, 1, 4, 2] | ['408', '408'] → ['493', '307'] | 차이 아님 | ['595', '408'] → ['540', '425'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trip-places/{id}/replace | [2, 1, 4, 2] | ['460', '600'] → ['363', '322'] | 줄어듦 | ['544', '600'] → ['538', '477'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trips | [6, 4, 4, 8] | ['246', '318'] → ['266', '309'] | 차이 아님 | ['508', '380'] → ['434', '511'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trips/{tripId}/days/{day}/optimize-route | [6, 4, 5, 8] | ['553', '401'] → ['324', '406'] | 차이 아님 | ['937', '1,016'] → ['358', '503'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trips/{tripId}/days/{day}/places | [4, 2, 6, 3] | ['623', '442'] → ['483', '342'] | 차이 아님 | ['941', '442'] → ['595', '473'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trips/{tripId}/days/{day}/restore | [6, 4, 5, 8] | ['425', '440'] → ['207', '182'] | 줄어듦 | ['690', '888'] → ['600', '367'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 100 | POST /api/trips/{tripId}/days/{day}/video-places | [4, 2, 6, 3] | ['539', '497'] → ['475', '270'] | 차이 아님 | ['770', '777'] → ['638', '577'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 150 | DELETE /api/trip-places/{id} | [24, 30, 33, 35] | ['1,493', '1,667'] → ['1,342', '1,445'] | 줄어듦 | ['2,887', '3,158'] → ['2,154', '2,686'] | 줄어듦 | [0.0, 0.0, 0.0, 0.0] |
| 150 | DELETE /api/trips/{id} | [8, 10, 9, 4] | ['2,417', '2,085'] → ['1,826', '2,297'] | 차이 아님 | ['3,625', '2,641'] → ['2,429', '2,919'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | PATCH /api/trip-places/{id}/details | [224, 198, 223, 244] | ['1,532', '1,602'] → ['1,433', '1,323'] | 줄어듦 | ['2,617', '2,536'] → ['2,781', '3,003'] | 늘어남 | [0.0, 1.0, 0.0, 1.21] |
| 150 | PATCH /api/trip-places/{id}/order | [85, 84, 85, 82] | ['1,774', '1,673'] → ['1,494', '1,414'] | 줄어듦 | ['2,961', '2,683'] → ['3,026', '2,648'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | PATCH /api/trips/{id}/dates | [8, 10, 9, 4] | ['2,566', '2,019'] → ['1,994', '2,456'] | 차이 아님 | ['3,080', '3,428'] → ['3,277', '2,875'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | PATCH /api/trips/{id}/title | [8, 10, 9, 4] | ['1,883', '1,916'] → ['1,666', '1,828'] | 차이 아님 | ['2,799', '2,288'] → ['2,942', '3,645'] | 늘어남 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trip-places/insert | [8, 10, 11, 12] | ['1,813', '1,892'] → ['1,808', '1,314'] | 차이 아님 | ['2,750', '3,153'] → ['2,838', '2,590'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trip-places/{id}/replace | [8, 10, 11, 12] | ['1,755', '1,783'] → ['1,828', '1,359'] | 차이 아님 | ['2,476', '2,300'] → ['3,030', '3,444'] | 늘어남 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trips | [8, 11, 10, 4] | ['1,655', '1,631'] → ['1,851', '2,283'] | 차이 아님 | ['2,998', '3,402'] → ['3,481', '4,024'] | 늘어남 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trips/{tripId}/days/{day}/optimize-route | [8, 10, 9, 4] | ['2,038', '1,828'] → ['1,859', '1,598'] | 차이 아님 | ['2,742', '2,260'] → ['2,238', '2,168'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trips/{tripId}/days/{day}/places | [8, 11, 12, 13] | ['2,526', '1,593'] → ['2,095', '1,358'] | 차이 아님 | ['3,168', '2,686'] → ['3,164', '3,500'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trips/{tripId}/days/{day}/restore | [8, 9, 9, 4] | ['1,676', '1,562'] → ['1,548', '1,365'] | 차이 아님 | ['2,908', '1,916'] → ['2,459', '2,005'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 150 | POST /api/trips/{tripId}/days/{day}/video-places | [8, 10, 11, 12] | ['1,946', '1,962'] → ['1,585', '1,624'] | 줄어듦 | ['2,630', '3,571'] → ['2,980', '3,649'] | 차이 아님 | [0.0, 0.0, 0.0, 0.0] |
| 200 | DELETE /api/trip-places/{id} | [22, 17, 20, 19] | ['5,045', '5,025'] → ['4,937', '4,737'] | 차이 아님 | ['5,872', '6,439'] → ['6,963', '5,766'] | 차이 아님 | [17.86, 15.0, 4.76, 17.39] |
| 200 | DELETE /api/trips/{id} | [12, 4, 7, 9] | ['5,022', '5,414'] → ['4,030', '4,718'] | 줄어듦 | ['5,879', '6,248'] → ['7,975', '5,998'] | 차이 아님 | [0.0, 20.0, 12.5, 10.0] |
| 200 | PATCH /api/trip-places/{id}/details | [178, 173, 158, 186] | ['4,603', '5,117'] → ['4,822', '4,603'] | 차이 아님 | ['6,144', '6,703'] → ['6,835', '6,517'] | 차이 아님 | [26.94, 27.0, 26.51, 20.51] |
| 200 | PATCH /api/trip-places/{id}/order | [52, 60, 58, 63] | ['4,582', '5,054'] → ['4,690', '4,573'] | 차이 아님 | ['6,179', '6,441'] → ['6,978', '6,319'] | 차이 아님 | [25.71, 20.78, 19.18, 21.25] |
| 200 | PATCH /api/trips/{id}/dates | [9, 4, 8, 10] | ['5,694', '5,193'] → ['5,335', '4,562'] | 차이 아님 | ['7,676', '7,060'] → ['7,254', '7,248'] | 차이 아님 | [25.0, 20.0, 0.0, 0.0] |
| 200 | PATCH /api/trips/{id}/title | [9, 4, 4, 10] | ['5,026', '4,912'] → ['4,278', '4,742'] | 차이 아님 | ['6,410', '5,975'] → ['4,897', '5,782'] | 차이 아님 | [16.67, 20.0, 50.0, 0.0] |
| 200 | POST /api/trip-places/insert | [10, 8, 5, 9] | ['4,511', '5,362'] → ['5,327', '4,406'] | 차이 아님 | ['5,904', '6,887'] → ['5,869', '5,853'] | 차이 아님 | [9.09, 20.0, 50.0, 0.0] |
| 200 | POST /api/trip-places/{id}/replace | [8, 6, 5, 8] | ['4,499', '4,927'] → ['5,664', '4,220'] | 차이 아님 | ['5,800', '6,746'] → ['7,570', '5,810'] | 차이 아님 | [27.27, 25.0, 37.5, 11.11] |
| 200 | POST /api/trips | [8, 3, 8, 6] | ['4,986', '4,566'] → ['4,467', '3,825'] | 차이 아님 | ['5,925', '5,535'] → ['7,625', '6,015'] | 차이 아님 | [30.77, 57.14, 33.33, 50.0] |
| 200 | POST /api/trips/{tripId}/days/{day}/optimize-route | [11, 6, 6, 9] | ['4,464', '5,447'] → ['5,662', '4,401'] | 차이 아님 | ['6,957', '5,891'] → ['6,878', '6,718'] | 차이 아님 | [15.38, 25.0, 50.0, 23.08] |
| 200 | POST /api/trips/{tripId}/days/{day}/places | [6, 8, 7, 9] | ['4,753', '5,509'] → ['4,199', '5,308'] | 차이 아님 | ['5,924', '6,494'] → ['6,536', '6,106'] | 차이 아님 | [41.67, 30.77, 50.0, 16.67] |
| 200 | POST /api/trips/{tripId}/days/{day}/restore | [11, 4, 8, 9] | ['4,726', '4,690'] → ['4,783', '4,536'] | 차이 아님 | ['5,549', '5,753'] → ['6,008', '5,854'] | 늘어남 | [0.0, 16.67, 11.11, 18.18] |
| 200 | POST /api/trips/{tripId}/days/{day}/video-places | [7, 6, 5, 4] | ['4,680', '5,033'] → ['4,458', '4,824'] | 차이 아님 | ['5,888', '5,565'] → ['5,082', '5,004'] | 줄어듦 | [30.0, 33.33, 50.0, 33.33] |

### 서버(단계 평균)

| 사용자 | 값 | before-1, before-2 | real-1, real-2 | 판정 |
|---|---|---|---|---|
| 50 | 입장 칸 잡는 시간 추정 ms(평균 칸 ÷ 들어간 요청/초) | [125, 136] | [111, 111] | 줄어듦 |
| 50 | 입장 대기 추정 ms(평균 대기 ÷ 온 요청/초) | [0, 13] | [7, 0] | 차이 아님 |
| 50 | 입장 칸 평균 | [1.9, 2.1] | [1.7, 1.7] | 줄어듦 |
| 50 | 입장 8/8 표본 % | [4, 7] | [3, 1] | 줄어듦 |
| 50 | 입장 대기 평균 | [0.0, 0.2] | [0.1, 0] | 차이 아님 |
| 50 | DB 연결 평균 | [3.4, 3.6] | [3.6, 3.2] | 차이 아님 |
| 50 | DB 10/10 표본 % | [7, 4] | [1, 4] | 차이 아님 |
| 50 | 연결 얻기 ms | [5.1, 4.1] | [5.0, 4.1] | 차이 아님 |
| 50 | 503 % (전체 요청) | [0.34, 0.21] | [0.1, 0.48] | 차이 아님 |
| 50 | 전체 성공만 p95 ms | [543.5, 529.5] | [564.5, 520.1] | 차이 아님 |
| 100 | 입장 칸 잡는 시간 추정 ms(평균 칸 ÷ 들어간 요청/초) | [161, 175] | [164, 150] | 차이 아님 |
| 100 | 입장 대기 추정 ms(평균 대기 ÷ 온 요청/초) | [61, 62] | [46, 55] | 줄어듦 |
| 100 | 입장 칸 평균 | [5.0, 5.3] | [5.0, 4.6] | 차이 아님 |
| 100 | 입장 8/8 표본 % | [32, 35] | [34, 24] | 차이 아님 |
| 100 | 입장 대기 평균 | [1.9, 1.9] | [1.4, 1.7] | 줄어듦 |
| 100 | DB 연결 평균 | [7.6, 7.8] | [7.4, 7.6] | 차이 아님 |
| 100 | DB 10/10 표본 % | [49, 54] | [39, 50] | 차이 아님 |
| 100 | 연결 얻기 ms | [16.1, 21.3] | [18.5, 16.8] | 차이 아님 |
| 100 | 503 % (전체 요청) | [0.26, 0.12] | [0.23, 0.19] | 차이 아님 |
| 100 | 전체 성공만 p95 ms | [714.0, 813.0] | [713.4, 731.4] | 차이 아님 |
| 150 | 입장 칸 잡는 시간 추정 ms(평균 칸 ÷ 들어간 요청/초) | [207, 209] | [208, 213] | 차이 아님 |
| 150 | 입장 대기 추정 ms(평균 대기 ÷ 온 요청/초) | [1103, 1134] | [1137, 1198] | 차이 아님 |
| 150 | 입장 칸 평균 | [8.0, 8.0] | [7.9, 8.0] | 차이 아님 |
| 150 | 입장 8/8 표본 % | [100, 100] | [96, 99] | 차이 아님 |
| 150 | 입장 대기 평균 | [44.8, 45.3] | [45.1, 47.7] | 차이 아님 |
| 150 | DB 연결 평균 | [9.9, 9.8] | [9.6, 9.7] | 줄어듦 |
| 150 | DB 10/10 표본 % | [92, 89] | [85, 91] | 차이 아님 |
| 150 | 연결 얻기 ms | [55.4, 58.1] | [63.0, 66.4] | 늘어남 |
| 150 | 503 % (전체 요청) | [3.79, 3.2] | [3.36, 4.3] | 차이 아님 |
| 150 | 전체 성공만 p95 ms | [2506.7, 2426.4] | [2681.6, 2807.8] | 늘어남 |
| 200 | 입장 칸 잡는 시간 추정 ms(평균 칸 ÷ 들어간 요청/초) | [387, 397] | [412, 392] | 차이 아님 |
| 200 | 입장 대기 추정 ms(평균 대기 ÷ 온 요청/초) | [2148, 2243] | [2255, 2174] | 차이 아님 |
| 200 | 입장 칸 평균 | [8.0, 8.0] | [8.0, 8.0] | 차이 아님 |
| 200 | 입장 8/8 표본 % | [100, 100] | [100, 100] | 차이 아님 |
| 200 | 입장 대기 평균 | [96.7, 96.8] | [95.6, 95.9] | 줄어듦 |
| 200 | DB 연결 평균 | [10.0, 10.0] | [9.8, 9.9] | 줄어듦 |
| 200 | DB 10/10 표본 % | [99, 97] | [93, 97] | 차이 아님 |
| 200 | 연결 얻기 ms | [119.1, 135.9] | [150.4, 140.9] | 늘어남 |
| 200 | 503 % (전체 요청) | [43.61, 42.31] | [43.44, 43.08] | 차이 아님 |
| 200 | 전체 성공만 p95 ms | [5691.9, 6195.0] | [6548.7, 5974.5] | 차이 아님 |

### 여행 쓰기 API 서버 처리 시간과 DB 문장 수(사용자 100명, 앱 지표)

| API | before-1, before-2 서버 ms | real-1, real-2 서버 ms | before DB 문장/요청 | real DB 문장/요청 |
|---|---|---|---|---|
| DELETE /api/trip-places/{id} | [300, 395] | [356, 271] | [5.0, 5.0] | [5.0, 5.0] |
| DELETE /api/trips/{id} | [961, 1159] | [501, 427] | [22.0, 25.9] | [9.2, 9.2] |
| PATCH /api/trip-places/{id}/details | [328, 361] | [239, 238] | [4.0, 4.0] | [4.0, 4.0] |
| PATCH /api/trip-places/{id}/order | [402, 425] | [311, 267] | [6.5, 6.5] | [5.1, 4.8] |
| PATCH /api/trips/{id}/dates | [726, 705] | [337, 344] | [12.0, 12.0] | [7.0, 7.0] |
| PATCH /api/trips/{id}/title | [513, 506] | [236, 237] | [6.0, 6.0] | [4.0, 4.0] |
| POST /api/trip-places/insert | [480, 399] | [461, 359] | [9.0, 9.0] | [8.0, 8.0] |
| POST /api/trip-places/{id}/replace | [496, 596] | [398, 382] | [8.0, 8.0] | [8.0, 8.0] |
| POST /api/trips | [298, 289] | [292, 352] | [6.0, 6.0] | [6.0, 6.0] |
| POST /api/trips/{tripId}/days/{day}/optimize-route | [572, 585] | [320, 385] | [8.7, 8.5] | [8.0, 7.2] |
| POST /api/trips/{tripId}/days/{day}/places | [555, 325] | [368, 320] | [7.5, 7.5] | [6.5, 6.7] |
| POST /api/trips/{tripId}/days/{day}/restore | [471, 512] | [312, 229] | [5.0, 5.0] | [4.0, 4.0] |
| POST /api/trips/{tripId}/days/{day}/video-places | [633, 628] | [477, 355] | [11.0, 12.0] | [8.7, 7.3] |

느려지기 시작: before [150, 150], real [150, 150]. DB 문장 수는 앱 지표라 변경 기록의 두 문장과 COMMIT을 세지 않는다(ADR 0082).

## S2 (gemini-slow-x10)

구간(서버 시각): {"before": [1798638516, 1798638766], "fault": [1798638766, 1798639066], "after": [1798639066, 1798639425]}. 시작 신호부터 시각표까지 0.3초. 돌아오는 시간(전체): 0초.

| 기능 | before 성공만 p95 / 전체 p95 / 503 % / 오류 % | fault | after | 돌아오는 시간 초 |
|---|---|---|---|---|
| admin_read | 1,098 / 1,098 / 0.0 / 0.0 | 949 / 949 / 0.0 / 0.0 | 779 / 779 / 0.0 / 0.0 | 0 |
| bookmarks | 706 / 787 / 0.0 / 0.0 | 552 / 677 / 0.0 / 0.0 | 558 / 739 / 0.0 / 0.0 | 돌아오지 않음 |
| chat | 6,877 / 6,877 / 0.0 / 0.0 | 23,229 / 23,229 / 0.0 / 0.0 | 4,864 / 4,864 / 0.0 / 0.0 | 20 |
| drafts | 615 / 630 / 0.0 / 0.0 | 650 / 650 / 0.0 / 0.0 | 638 / 638 / 0.0 / 0.0 | 120 |
| 대안 | 1,067 / 1,067 / 0.0 / 0.0 | 1,048 / 1,048 / 0.0 / 0.0 | 703 / 703 / 0.0 / 0.0 | 0 |
| 빈 시간 추천 | 1,867 / 1,867 / 1.12 / 1.12 | 1,397 / 1,397 / 0.0 / 0.0 | 1,142 / 1,142 / 0.0 / 0.0 | 0 |
| 홈 | 410 / 410 / 0.0 / 0.0 | 380 / 380 / 0.0 / 0.0 | 345 / 345 / 0.0 / 0.0 | 0 |
| 메모 | 436 / 436 / 0.0 / 0.0 | 414 / 414 / 0.0 / 0.0 | 429 / 429 / 0.0 / 0.0 | 0 |
| 순서 | 594 / 594 / 0.0 / 0.0 | 564 / 564 / 0.0 / 0.0 | 560 / 560 / 0.0 / 0.0 | 0 |
| 분석 진행 보기 | 368 / 368 / 0.0 / 0.0 | 294 / 294 / 0.0 / 0.0 | 274 / 274 / 0.0 / 0.0 | 0 |
| 장소 상세·사진 | 629 / 629 / 0.0 / 0.0 | 558 / 558 / 0.0 / 0.0 | 538 / 538 / 0.0 / 0.0 | 0 |
| 여행 보기 | 1,156 / 1,156 / 0.53 / 0.53 | 931 / 931 / 0.0 / 0.0 | 893 / 893 / 0.07 / 0.07 | 20 |
| mix_trip(빈 시간 추천 뺌) | 345 / 345 / 0.0 / 0.0 | 320 / 320 / 0.0 / 0.0 | 329 / 329 / 0.0 / 0.0 | - |
| places_edit | 550 / 550 / 0.0 / 0.0 | 529 / 529 / 0.0 / 0.0 | 506 / 506 / 0.0 / 0.0 | 0 |
| places_read | 402 / 472 / 0.0 / 0.0 | 394 / 425 / 0.0 / 0.0 | 437 / 566 / 0.0 / 0.0 | 60 |
| push_reg | 355 / 355 / 0.0 / 0.0 | 524 / 524 / 0.0 / 0.0 | 471 / 471 / 0.0 / 0.0 | 돌아오지 않음 |
| replan | 387 / 387 / 0.0 / 0.0 | 436 / 436 / 0.0 / 0.0 | 276 / 276 / 0.0 / 0.0 | 270 |
| search | 3,910 / 3,910 / 0.0 / 0.0 | 25,517 / 27,886 / 0.0 / 4.55 | 3,751 / 3,751 / 0.0 / 0.0 | 40 |
| settings | 652 / 652 / 0.0 / 0.0 | 488 / 488 / 0.0 / 0.0 | 479 / 479 / 0.0 / 0.0 | 210 |
| share | 851 / 851 / 0.0 / 0.0 | 547 / 527 / 0.0 / 0.0 | 712 / 601 / 0.0 / 0.0 | 50 |
| trip_edit | 581 / 581 / 0.0 / 0.0 | 555 / 555 / 0.0 / 0.0 | 529 / 529 / 0.0 / 0.0 | 60 |
| trip_place_edit | 654 / 654 / 0.0 / 0.0 | 621 / 611 / 0.0 / 0.0 | 579 / 579 / 0.0 / 0.0 | 70 |
| trip_share | 1,246 / 1,246 / 0.0 / 0.0 | 1,097 / 1,097 / 0.0 / 0.0 | 1,194 / 1,194 / 0.0 / 0.0 | 돌아오지 않음 |
| video_plan | 748 / 748 / 0.0 / 0.0 | 680 / 680 / 0.0 / 0.0 | 745 / 745 / 0.0 / 0.0 | 240 |

| 서버 | before | fault | after |
|---|---|---|---|
| db_active_mean | 7.7 | 7.4 | 6.4 |
| db_full_pct | 52 | 41 | 32 |
| adm_active_mean | 5.2 | 4.9 | 4.1 |
| adm_full_pct | 36 | 33 | 25 |
| adm_waiting_mean | 1.5 | 1.2 | 1.0 |
| full_gc | 227 | 298 | 337 |
| gc_pause_pct | 17.2 | 18.8 | 17.7 |
| app_cpu | 43 | 41 | 39 |

응답 상태(첫 시도 수, fault 구간, API별):

- DELETE /api/bookmarks/folders/{id}: {"204": 21}
- DELETE /api/bookmarks/{id}: {"204": 23}
- DELETE /api/conversations/{sessionId}: {"204": 21}
- DELETE /api/places/pending/{jobId}: {"409": 25}
- DELETE /api/places/{id}: {"204": 2}
- DELETE /api/push/expo-tokens: {"204": 6}
- DELETE /api/push/subscriptions: {"204": 6}
- DELETE /api/share-key: {"204": 6}
- DELETE /api/trip-places/{id}: {"204": 46}
- DELETE /api/trips/{id}: {"204": 11}
- DELETE /api/trips/{id}/members/{userId}: {"204": 6}
- DELETE /api/trips/{id}/share-link: {"204": 7}
- GET /api/admin/actions: {"200": 4}
- GET /api/admin/ai-metrics: {"200": 4}
- GET /api/admin/analytics/dashboard: {"200": 5}
- GET /api/admin/analytics/server: {"200": 4}
- GET /api/admin/analytics/server/status: {"200": 4}
- GET /api/admin/analytics/status: {"200": 4}
- GET /api/admin/dashboard/ai: {"200": 4}
- GET /api/admin/dashboard/funnel: {"200": 4}
- GET /api/admin/dashboard/pipeline: {"200": 4}
- GET /api/admin/dashboard/server: {"200": 4}
- GET /api/admin/dashboard/summary: {"200": 5}
- GET /api/admin/dashboard/usage: {"200": 5}
- GET /api/admin/users: {"200": 5}
- GET /api/admin/users/{id}: {"200": 5}
- GET /api/auth/me: {"200": 641}
- GET /api/bookmarks: {"200": 1206}
- GET /api/bookmarks/folders: {"200": 565}
- GET /api/me/analytics-consent: {"200": 641}
- GET /api/notifications: {"200": 641}
- GET /api/places: {"200": 647}
- GET /api/places/pending: {"200": 767}
- GET /api/places/search: {"200": 4}
- GET /api/places/videos/{jobId}/analysis-result: {"200": 8}
- GET /api/places/videos/{jobId}/history: {"200": 11}
- GET /api/places/videos/{jobId}/history/{resultId}: {"200": 10}
- GET /api/places/videos/{jobId}/trip: {"200": 5}
- GET /api/places/{id}: {"200": 7}
- GET /api/places/{id}/details: {"0": 1, "200": 9}
- GET /api/public/trips/{token}: {"200": 6}
- GET /api/saved-places/{id}/details: {"404": 2}
- GET /api/trip-drafts/auto: {"200": 641}
- GET /api/trip-drafts/{id}: {"200": 77}
- GET /api/trip-places/{id}/alternatives: {"200": 81}
- GET /api/trip-places/{id}/details: {"200": 1045}
- GET /api/trip-places/{id}/photos: {"200": 1045}
- GET /api/trips: {"200": 641}
- GET /api/trips/{id}: {"200": 544}
- GET /api/trips/{id}/share-link: {"200": 544}
- GET /api/trips/{tripId}/days/{day}/gap-recommendations: {"200": 628}
- GET /api/trips/{tripId}/replan/{jobId}: {"200": 6}
- PATCH /api/bookmarks/{id}: {"200": 21}
- PATCH /api/places/{id}/day: {"200": 33}
- PATCH /api/places/{id}/location: {"200": 33}
- PATCH /api/places/{id}/order: {"200": 33}
- PATCH /api/trip-places/{id}/details: {"200": 323}
- PATCH /api/trip-places/{id}/order: {"200": 126}
- PATCH /api/trips/{id}/dates: {"200": 11}
- PATCH /api/trips/{id}/title: {"200": 11}
- POST /api/bookmarks: {"200": 21}
- POST /api/bookmarks/folders: {"200": 21}
- POST /api/bookmarks/saved-place: {"200": 2, "422": 19}
- POST /api/conversations/{sessionId}/messages: {"200": 11}
- POST /api/me/consents: {"204": 6}
- POST /api/notifications/{id}/dismiss: {"204": 6}
- POST /api/places/videos/{jobId}/confirm-trip: {"200": 3}
- POST /api/places/videos/{jobId}/days/{day}/optimize-route: {"200": 7}
- POST /api/places/videos/{jobId}/itinerary: {"202": 7}
- POST /api/public/trips/{token}/copy: {"201": 7}
- POST /api/public/trips/{token}/join: {"200": 6}
- POST /api/push/expo-tokens: {"204": 6}
- POST /api/push/subscriptions: {"204": 6}
- POST /api/recommendations: {"200": 8}
- POST /api/share-key: {"200": 6}
- POST /api/shares: {"200": 5, "202": 36}
- POST /api/trip-drafts: {"202": 11}
- POST /api/trip-drafts/replay: {"200": 11}
- POST /api/trip-drafts/{id}/approve: {"200": 1, "409": 5}
- POST /api/trip-drafts/{id}/dismiss: {"204": 4}
- POST /api/trip-places/insert: {"200": 15}
- POST /api/trip-places/{id}/replace: {"200": 15}
- POST /api/trips: {"200": 11}
- POST /api/trips/{id}/share-link: {"201": 6}
- POST /api/trips/{id}/share-link/rotate: {"200": 7}
- POST /api/trips/{tripId}/days/{day}/optimize-route: {"200": 11}
- POST /api/trips/{tripId}/days/{day}/places: {"200": 15, "409": 2}
- POST /api/trips/{tripId}/days/{day}/restore: {"200": 11}
- POST /api/trips/{tripId}/days/{day}/video-places: {"200": 16, "409": 1}
- POST /api/trips/{tripId}/replan: {"202": 6, "400": 2}
- PUT /api/me/analytics-consent: {"200": 6}

외부 호출(시험 DB api_call_logs, fault 구간): 호출 / 다시 시도(attempts 합 - 줄 수) / 끝내 실패.
Google 호출은 앱이 시도 수를 남기지 않아(attempts 1) 다시 시도는 아래 가짜 서버 시도 수와 이 줄 수의 차이로 본다.
시험 DB 시각은 32400초 밀려 있어 빼고 잘랐다(db_shift).

- gemini conversation-query-embedding: 17 / 0 / 0
- gemini conversation-turn: 38 / 0 / 5
- gemini extract_places.collect: 6 / 0 / 0
- gemini extract_places.filter: 6 / 0 / 0
- gemini generate_itinerary: 7 / 0 / 0
- gemini place-embedding-batch: 2 / 0 / 2
- gemini summarize_reviews: 2 / 0 / 0
- gemini tag_places: 1 / 0 / 0
- gemini trip-plan.draft: 7 / 3 / 1
- google-places nearby-search-alternative: 1757 / 0 / 0
- google-places place-details: 3 / 0 / 0
- google-places text-search-hours: 216 / 0 / 0
- internal conversation-tool-find_alternatives: 17 / 0 / 0
- internal trip-replan: 6 / 0 / 0
- kakao keyword_search: 24 / 0 / 0

가짜 서버가 받은 시도(구간별 상태 수):

- gemini conversation-query-embedding: {"before": {"200": 18}, "gemini-slow-x10": {"200": 17}, "after": {"200": 25}}
- gemini conversation-turn: {"before": {"200": 36}, "gemini-slow-x10": {"200": 37, "503": 1}, "after": {"200": 50}}
- gemini extract_places.collect: {"before": {"200": 14}, "gemini-slow-x10": {"200": 7, "503": 1}, "after": {"200": 17, "503": 2}}
- gemini extract_places.filter: {"before": {"200": 14, "503": 2}, "gemini-slow-x10": {"200": 6}, "after": {"200": 18, "503": 2}}
- gemini generate_itinerary: {"before": {"200": 5}, "gemini-slow-x10": {"200": 7}, "after": {"200": 10}}
- gemini place-embedding-batch: {"before": {"200": 11}, "gemini-slow-x10": {"200": 2}, "after": {"200": 6}}
- gemini summarize_reviews: {"before": {"200": 1}, "gemini-slow-x10": {"200": 3}, "after": {"200": 7}}
- gemini tag_places: {"before": {"200": 8}, "gemini-slow-x10": {"200": 1}}
- gemini trip-plan.draft: {"before": {"200": 9}, "gemini-slow-x10": {"200": 10}, "after": {"200": 25, "503": 6}}
- google nearby-search-alternative: {"before": {"200": 2235, "503": 2}, "gemini-slow-x10": {"200": 1765, "503": 1}, "after": {"200": 1631, "503": 2}}
- google place-details: {"before": {"200": 1}, "gemini-slow-x10": {"200": 3}, "after": {"200": 7}}
- google text-search-hours: {"before": {"200": 395}, "gemini-slow-x10": {"200": 241}, "after": {"200": 388}}
- kakao keyword_search: {"before": {"200": 56}, "gemini-slow-x10": {"200": 24}, "after": {"200": 70}}

## S3 (fail30-gemini-google)

구간(서버 시각): {"before": [1798639588, 1798639838], "fault": [1798639838, 1798640138], "after": [1798640138, 1798640497]}. 시작 신호부터 시각표까지 0.8초. 돌아오는 시간(전체): 0초.

| 기능 | before 성공만 p95 / 전체 p95 / 503 % / 오류 % | fault | after | 돌아오는 시간 초 |
|---|---|---|---|---|
| admin_read | 1,040 / 1,040 / 0.0 / 0.0 | 956 / 956 / 0.0 / 0.0 | 956 / 956 / 0.0 / 0.0 | 0 |
| bookmarks | 569 / 734 / 0.0 / 0.0 | 589 / 937 / 0.0 / 0.65 | 670 / 978 / 0.0 / 0.0 | 돌아오지 않음 |
| chat | 6,249 / 6,249 / 0.0 / 0.0 | 4,237 / 4,237 / 0.0 / 0.0 | 5,058 / 5,058 / 0.0 / 0.0 | 140 |
| drafts | 698 / 698 / 0.0 / 0.0 | 604 / 604 / 0.0 / 0.0 | 537 / 537 / 0.0 / 0.0 | 100 |
| 대안 | 978 / 978 / 0.0 / 0.0 | 3,198 / 3,198 / 0.0 / 0.0 | 951 / 951 / 0.0 / 0.0 | 20 |
| 빈 시간 추천 | 1,914 / 1,914 / 3.45 / 3.45 | 3,492 / 3,469 / 15.69 / 15.69 | 1,178 / 1,178 / 0.0 / 0.0 | 0 |
| 홈 | 381 / 381 / 0.0 / 0.0 | 402 / 402 / 0.0 / 0.0 | 387 / 387 / 0.0 / 0.0 | 10 |
| 메모 | 467 / 467 / 0.0 / 0.0 | 530 / 530 / 0.0 / 0.0 | 426 / 426 / 0.0 / 0.0 | 30 |
| 순서 | 514 / 514 / 0.0 / 0.0 | 510 / 510 / 0.0 / 0.0 | 567 / 567 / 0.0 / 0.0 | 0 |
| 분석 진행 보기 | 210 / 210 / 0.0 / 0.0 | 278 / 278 / 0.0 / 0.0 | 324 / 324 / 0.0 / 0.0 | 50 |
| 장소 상세·사진 | 606 / 606 / 0.0 / 0.0 | 564 / 564 / 0.0 / 0.0 | 563 / 563 / 0.0 / 0.0 | 0 |
| 여행 보기 | 1,181 / 1,176 / 0.32 / 0.32 | 2,385 / 2,291 / 4.29 / 4.29 | 904 / 906 / 0.07 / 0.07 | 0 |
| mix_trip(빈 시간 추천 뺌) | 366 / 366 / 0.0 / 0.0 | 347 / 347 / 0.0 / 0.0 | 356 / 356 / 0.0 / 0.0 | - |
| places_edit | 513 / 513 / 0.0 / 0.0 | 524 / 524 / 0.0 / 0.0 | 504 / 504 / 0.0 / 0.0 | 40 |
| places_read | 554 / 794 / 0.0 / 0.0 | 470 / 727 / 0.0 / 0.0 | 620 / 700 / 0.0 / 1.33 | 0 |
| push_reg | 465 / 465 / 0.0 / 0.0 | 385 / 385 / 0.0 / 0.0 | 592 / 592 / 0.0 / 0.0 | 돌아오지 않음 |
| replan | 445 / 445 / 0.0 / 0.0 | 298 / 298 / 0.0 / 0.0 | - / 153 / 0.0 / 0.0 | 돌아오지 않음 |
| search | 3,932 / 3,932 / 0.0 / 0.0 | 3,876 / 11,689 / 0.0 / 3.85 | 6,069 / 18,827 / 0.0 / 2.56 | 10 |
| settings | 428 / 428 / 0.0 / 0.0 | 459 / 459 / 0.0 / 0.0 | 535 / 535 / 0.0 / 0.0 | 돌아오지 않음 |
| share | 752 / 752 / 0.0 / 0.0 | 546 / 501 / 0.0 / 0.0 | 619 / 586 / 0.0 / 0.0 | 40 |
| trip_edit | 620 / 620 / 0.0 / 0.0 | 543 / 543 / 0.0 / 0.0 | 621 / 621 / 0.0 / 0.0 | 140 |
| trip_place_edit | 646 / 646 / 0.0 / 0.0 | 614 / 614 / 0.0 / 0.0 | 619 / 619 / 0.0 / 0.0 | 돌아오지 않음 |
| trip_share | 1,255 / 1,255 / 0.0 / 0.0 | 1,155 / 1,155 / 0.0 / 0.0 | 1,357 / 1,357 / 0.0 / 0.0 | 돌아오지 않음 |
| video_plan | 905 / 905 / 0.0 / 0.0 | 705 / 705 / 0.0 / 0.0 | 639 / 639 / 0.0 / 0.0 | 돌아오지 않음 |

| 서버 | before | fault | after |
|---|---|---|---|
| db_active_mean | 7.4 | 6.9 | 6.3 |
| db_full_pct | 38 | 32 | 33 |
| adm_active_mean | 4.6 | 5.8 | 4.7 |
| adm_full_pct | 28 | 39 | 34 |
| adm_waiting_mean | 1.1 | 1.6 | 1.5 |
| full_gc | 222 | 299 | 344 |
| gc_pause_pct | 16.8 | 19.0 | 18.1 |
| app_cpu | 42 | 42 | 40 |

응답 상태(첫 시도 수, fault 구간, API별):

- DELETE /api/bookmarks/folders/{id}: {"204": 19}
- DELETE /api/bookmarks/{id}: {"204": 20}
- DELETE /api/conversations/{sessionId}: {"204": 19}
- DELETE /api/places/pending/{jobId}: {"409": 31}
- DELETE /api/places/{id}: {"204": 2}
- DELETE /api/push/expo-tokens: {"204": 6}
- DELETE /api/push/subscriptions: {"204": 6}
- DELETE /api/share-key: {"204": 4}
- DELETE /api/trip-places/{id}: {"204": 34}
- DELETE /api/trips/{id}: {"204": 10}
- DELETE /api/trips/{id}/members/{userId}: {"204": 6}
- DELETE /api/trips/{id}/share-link: {"204": 6}
- GET /api/admin/actions: {"200": 4}
- GET /api/admin/ai-metrics: {"200": 4}
- GET /api/admin/analytics/dashboard: {"200": 5}
- GET /api/admin/analytics/server: {"200": 4}
- GET /api/admin/analytics/server/status: {"200": 4}
- GET /api/admin/analytics/status: {"200": 4}
- GET /api/admin/dashboard/ai: {"200": 4}
- GET /api/admin/dashboard/funnel: {"200": 4}
- GET /api/admin/dashboard/pipeline: {"200": 4}
- GET /api/admin/dashboard/server: {"200": 4}
- GET /api/admin/dashboard/summary: {"200": 5}
- GET /api/admin/dashboard/usage: {"200": 5}
- GET /api/admin/users: {"200": 5}
- GET /api/admin/users/{id}: {"200": 5}
- GET /api/auth/me: {"200": 625}
- GET /api/bookmarks: {"200": 1176}
- GET /api/bookmarks/folders: {"200": 551}
- GET /api/me/analytics-consent: {"200": 625}
- GET /api/notifications: {"200": 625}
- GET /api/places: {"200": 631}
- GET /api/places/pending: {"200": 744}
- GET /api/places/search: {"200": 5}
- GET /api/places/videos/{jobId}/analysis-result: {"200": 10}
- GET /api/places/videos/{jobId}/history: {"200": 7}
- GET /api/places/videos/{jobId}/history/{resultId}: {"200": 10}
- GET /api/places/videos/{jobId}/trip: {"200": 6}
- GET /api/places/{id}: {"200": 6}
- GET /api/places/{id}/details: {"0": 1, "200": 9}
- GET /api/public/trips/{token}: {"200": 6}
- GET /api/saved-places/{id}/details: {"404": 4}
- GET /api/trip-drafts/auto: {"200": 625}
- GET /api/trip-drafts/{id}: {"200": 75}
- GET /api/trip-places/{id}/alternatives: {"200": 86}
- GET /api/trip-places/{id}/details: {"200": 1045}
- GET /api/trip-places/{id}/photos: {"200": 1045}
- GET /api/trips: {"200": 625}
- GET /api/trips/{id}: {"200": 532}
- GET /api/trips/{id}/share-link: {"200": 532}
- GET /api/trips/{tripId}/days/{day}/gap-recommendations: {"200": 504, "503": 130}
- GET /api/trips/{tripId}/replan/{jobId}: {"200": 6}
- PATCH /api/bookmarks/{id}: {"200": 19}
- PATCH /api/places/{id}/day: {"200": 30}
- PATCH /api/places/{id}/location: {"200": 30}
- PATCH /api/places/{id}/order: {"200": 30}
- PATCH /api/trip-places/{id}/details: {"200": 317}
- PATCH /api/trip-places/{id}/order: {"200": 125}
- PATCH /api/trips/{id}/dates: {"200": 10}
- PATCH /api/trips/{id}/title: {"200": 10}
- POST /api/bookmarks: {"200": 19}
- POST /api/bookmarks/folders: {"200": 19}
- POST /api/bookmarks/saved-place: {"200": 1, "422": 17, "500": 1}
- POST /api/conversations/{sessionId}/messages: {"200": 8}
- POST /api/me/consents: {"204": 4}
- POST /api/notifications/{id}/dismiss: {"204": 4}
- POST /api/places/videos/{jobId}/confirm-trip: {"200": 2}
- POST /api/places/videos/{jobId}/days/{day}/optimize-route: {"200": 6}
- POST /api/places/videos/{jobId}/itinerary: {"202": 6}
- POST /api/public/trips/{token}/copy: {"201": 6}
- POST /api/public/trips/{token}/join: {"200": 6}
- POST /api/push/expo-tokens: {"204": 6}
- POST /api/push/subscriptions: {"204": 6}
- POST /api/recommendations: {"200": 11}
- POST /api/share-key: {"200": 4}
- POST /api/shares: {"200": 12, "202": 25}
- POST /api/trip-drafts: {"202": 11}
- POST /api/trip-drafts/replay: {"200": 11}
- POST /api/trip-drafts/{id}/approve: {"200": 1, "409": 6}
- POST /api/trip-drafts/{id}/dismiss: {"204": 3}
- POST /api/trip-places/insert: {"200": 11}
- POST /api/trip-places/{id}/replace: {"200": 11}
- POST /api/trips: {"200": 10}
- POST /api/trips/{id}/share-link: {"201": 6}
- POST /api/trips/{id}/share-link/rotate: {"200": 6}
- POST /api/trips/{tripId}/days/{day}/optimize-route: {"200": 10}
- POST /api/trips/{tripId}/days/{day}/places: {"200": 11, "409": 2}
- POST /api/trips/{tripId}/days/{day}/restore: {"200": 10}
- POST /api/trips/{tripId}/days/{day}/video-places: {"200": 12, "409": 1}
- POST /api/trips/{tripId}/replan: {"202": 6, "400": 3}
- PUT /api/me/analytics-consent: {"200": 4}

외부 호출(시험 DB api_call_logs, fault 구간): 호출 / 다시 시도(attempts 합 - 줄 수) / 끝내 실패.
Google 호출은 앱이 시도 수를 남기지 않아(attempts 1) 다시 시도는 아래 가짜 서버 시도 수와 이 줄 수의 차이로 본다.
시험 DB 시각은 32400초 밀려 있어 빼고 잘랐다(db_shift).

- gemini conversation-query-embedding: 13 / 0 / 8
- gemini conversation-turn: 32 / 0 / 8
- gemini extract_places.collect: 14 / 9 / 0
- gemini extract_places.filter: 14 / 0 / 0
- gemini generate_itinerary: 6 / 2 / 0
- gemini place-embedding-batch: 1 / 0 / 0
- gemini summarize_reviews: 3 / 1 / 0
- gemini trip-plan.draft: 8 / 2 / 0
- google-places nearby-search-alternative: 1498 / 0 / 32
- google-places place-details: 2 / 0 / 0
- google-places text-search-hours: 249 / 0 / 5
- internal conversation-tool-find_alternatives: 13 / 0 / 0
- internal trip-replan: 6 / 0 / 0
- kakao keyword_search: 56 / 0 / 0

가짜 서버가 받은 시도(구간별 상태 수):

- gemini conversation-query-embedding: {"before": {"200": 25}, "fail30-gemini-google": {"200": 5, "429": 7, "500": 1}, "after": {"200": 29}}
- gemini conversation-turn: {"before": {"200": 49, "503": 1}, "fail30-gemini-google": {"500": 6, "200": 24, "429": 2}, "after": {"200": 58}}
- gemini extract_places.collect: {"before": {"200": 14}, "fail30-gemini-google": {"429": 3, "500": 5, "200": 16, "503": 3}, "after": {"200": 19, "503": 1}}
- gemini extract_places.filter: {"before": {"200": 14, "503": 2}, "fail30-gemini-google": {"200": 16, "500": 1, "503": 1}, "after": {"503": 1, "200": 18}}
- gemini generate_itinerary: {"before": {"200": 5}, "fail30-gemini-google": {"429": 2, "200": 6}, "after": {"200": 5}}
- gemini place-embedding-batch: {"before": {"200": 11}, "fail30-gemini-google": {"200": 1}, "after": {"200": 4}}
- gemini summarize_reviews: {"before": {"200": 3}, "fail30-gemini-google": {"200": 2, "500": 1}, "after": {"200": 9, "503": 2}}
- gemini tag_places: {"before": {"200": 7}, "after": {"200": 1}}
- gemini trip-plan.draft: {"before": {"200": 8}, "fail30-gemini-google": {"200": 9, "429": 1}, "after": {"200": 29, "503": 7}}
- google nearby-search-alternative: {"before": {"200": 2217, "503": 2}, "fail30-gemini-google": {"200": 1474, "500": 285, "429": 325, "503": 1}, "after": {"200": 1698, "503": 2}}
- google place-details: {"before": {"200": 3}, "fail30-gemini-google": {"200": 2, "429": 2}, "after": {"200": 9}}
- google text-search-hours: {"before": {"200": 386}, "fail30-gemini-google": {"200": 269, "429": 48, "500": 58}, "after": {"200": 338}}
- kakao keyword_search: {"before": {"200": 56}, "fail30-gemini-google": {"200": 58}, "after": {"200": 80}}

## M3 바깥 호출

| 묶음 | 바깥으로 나가려 한 패킷 | 가짜 서버 모르는 호출 |
|---|---|---|
| fixed-1 | 0 | 0 |
| real-1 | 0 | 0 |
| fixed-2 | 0 | 0 |
| real-2 | 0 | 0 |
| before-1 | 0 | 0 |
| before-2 | 0 | 0 |
| s2 | 0 | 0 |
| s3 | 0 | 0 |

## 더 본 표(결과를 보고 더함, 판정 기준과 상관없음)

### 외부 응답을 기다리는 API, 사용자 50·100명 단계(묶음 첫 320초) 성공만 p50 / p95 / 최대 ms (성공 수)

| API | fixed-1 | real-1 | fixed-2 | real-2 |
|---|---|---|---|---|
| POST /api/conversations/{sessionId}/messages | 13,900 / 14,216 / 14,216 (9) | 4,486 / 7,107 / 7,107 (11) | 13,953 / 14,482 / 14,482 (7) | 4,443 / 7,738 / 7,738 (8) |
| GET /api/places/{id}/details | 178 / 178 / 178 (1) | 181 / 181 / 181 (1) | 212 / 7,674 / 7,674 (4) | 178 / 3,707 / 3,707 (4) |
| POST /api/recommendations | 7,403 / 8,111 / 8,111 (8) | 2,894 / 4,886 / 4,886 (10) | 7,328 / 8,303 / 8,303 (7) | 1,018 / 4,057 / 4,057 (12) |
| GET /api/trips/{tripId}/days/{day}/gap-recommendations | 769 / 1,525 / 4,055 (539) | 795 / 1,895 / 7,864 (512) | 766 / 1,702 / 4,076 (525) | 813 / 1,879 / 7,092 (516) |
| GET /api/trip-places/{id}/alternatives | 457 / 879 / 954 (68) | 402 / 711 / 1,311 (64) | 546 / 981 / 1,029 (50) | 442 / 989 / 1,185 (61) |

### 4xx·5xx·응답 없음(0), 묶음 전체 첫 시도, 상태와 API별 수

- fixed-1: 400 POST /api/trips/{tripId}/replan 4, 404 GET /api/saved-places/{id}/details 19, 409 DELETE /api/places/pending/{jobId} 36, 409 POST /api/trip-drafts/{id}/approve 8, 409 POST /api/trips/{tripId}/days/{day}/places 2, 422 POST /api/bookmarks/saved-place 50
  - 503 합 4109: GET /api/trips/{tripId}/days/{day}/gap-recommendations 638, GET /api/bookmarks 497, GET /api/places/pending 377, GET /api/places 335, GET /api/trips 309, GET /api/notifications 301, GET /api/trip-drafts/auto 300, GET /api/me/analytics-consent 283 외
- real-1: 0 GET /api/places/{id}/details 1, 400 POST /api/trips/{tripId}/replan 3, 404 GET /api/saved-places/{id}/details 17, 409 DELETE /api/places/pending/{jobId} 30, 409 POST /api/trip-drafts/{id}/approve 13, 409 POST /api/trips/{tripId}/days/{day}/places 4, 422 POST /api/bookmarks/saved-place 48
  - 503 합 4136: GET /api/trips/{tripId}/days/{day}/gap-recommendations 685, GET /api/bookmarks 514, GET /api/places/pending 375, GET /api/places 330, GET /api/notifications 299, GET /api/trip-drafts/auto 295, GET /api/trips 288, GET /api/me/analytics-consent 266 외
- fixed-2: 400 POST /api/trips/{tripId}/replan 4, 404 GET /api/saved-places/{id}/details 15, 409 DELETE /api/places/pending/{jobId} 43, 409 POST /api/trip-drafts/{id}/approve 9, 409 POST /api/trips/{tripId}/days/{day}/places 3, 409 POST /api/trips/{tripId}/days/{day}/video-places 1, 422 POST /api/bookmarks/saved-place 42
  - 503 합 4157: GET /api/trips/{tripId}/days/{day}/gap-recommendations 688, GET /api/bookmarks 484, GET /api/places/pending 397, GET /api/places 346, GET /api/trip-drafts/auto 314, GET /api/trips 311, GET /api/notifications 286, GET /api/me/analytics-consent 284 외
- real-2: 0 GET /api/places/{id}/details 1, 400 POST /api/trips/{tripId}/replan 5, 404 GET /api/saved-places/{id}/details 13, 409 DELETE /api/places/pending/{jobId} 44, 409 POST /api/trip-drafts/{id}/approve 6, 409 POST /api/trips/{tripId}/days/{day}/places 3, 422 POST /api/bookmarks/saved-place 50
  - 503 합 4291: GET /api/trips/{tripId}/days/{day}/gap-recommendations 712, GET /api/bookmarks 530, GET /api/places/pending 385, GET /api/places 356, GET /api/trips 321, GET /api/trip-drafts/auto 315, GET /api/notifications 309, GET /api/me/analytics-consent 293 외
- before-1: 0 GET /api/saved-places/{id}/details 1, 400 POST /api/trips/{tripId}/replan 3, 404 GET /api/saved-places/{id}/details 16, 409 DELETE /api/places/pending/{jobId} 34, 409 POST /api/trip-drafts/{id}/approve 5, 409 POST /api/trips/{tripId}/days/{day}/places 3, 409 POST /api/trips/{tripId}/days/{day}/video-places 1, 422 POST /api/bookmarks/saved-place 46
  - 503 합 4251: GET /api/trips/{tripId}/days/{day}/gap-recommendations 688, GET /api/bookmarks 506, GET /api/places/pending 393, GET /api/places 361, GET /api/trip-drafts/auto 308, GET /api/trips 301, GET /api/me/analytics-consent 294, GET /api/notifications 294 외
- before-2: 0 GET /api/places/{id}/details 2, 400 POST /api/trips/{tripId}/replan 4, 404 GET /api/saved-places/{id}/details 14, 409 DELETE /api/places/pending/{jobId} 34, 409 POST /api/trip-drafts/{id}/approve 12, 409 POST /api/trips/{tripId}/days/{day}/places 4, 409 POST /api/trips/{tripId}/days/{day}/video-places 1, 422 POST /api/bookmarks/saved-place 51
  - 503 합 4113: GET /api/trips/{tripId}/days/{day}/gap-recommendations 673, GET /api/bookmarks 495, GET /api/places/pending 387, GET /api/places 334, GET /api/trips 317, GET /api/trip-drafts/auto 311, GET /api/notifications 278, GET /api/me/analytics-consent 268 외
- s2: 0 GET /api/places/{id}/details 1, 400 POST /api/trips/{tripId}/replan 8, 404 GET /api/saved-places/{id}/details 11, 409 DELETE /api/places/pending/{jobId} 58, 409 POST /api/trip-drafts/{id}/approve 15, 409 POST /api/trips/{tripId}/days/{day}/places 4, 409 POST /api/trips/{tripId}/days/{day}/video-places 3, 422 POST /api/bookmarks/saved-place 52
  - 503 합 45: GET /api/trips/{tripId}/days/{day}/gap-recommendations 45 외
- s3: 0 GET /api/places/{id}/details 2, 0 GET /api/saved-places/{id}/details 1, 400 POST /api/trips/{tripId}/replan 12, 404 GET /api/saved-places/{id}/details 20, 409 DELETE /api/places/pending/{jobId} 64, 409 POST /api/trip-drafts/{id}/approve 16, 409 POST /api/trips/{tripId}/days/{day}/places 3, 409 POST /api/trips/{tripId}/days/{day}/video-places 3, 422 POST /api/bookmarks/saved-place 45, 500 POST /api/bookmarks/saved-place 1
  - 503 합 174: GET /api/trips/{tripId}/days/{day}/gap-recommendations 174 외

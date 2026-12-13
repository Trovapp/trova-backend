## 분석 1건마다 (자식 CPU = yt-dlp·ffmpeg·ffprobe, 단계 CPU = Python + 그 단계 자식, ms)

| 회차 | 영상 | 상태 | 끝(초) | 자식 CPU | download | audio | frames | gemini |
|---|---|---|---|---|---|---|---|---|
| r1-before | DQRNtv2kvpJ | DONE | 145 | 2006 | 717 | 177 | 1040 | 28 |
| r1-before | DX-rrm8BHCr | DONE | 191 | 5172 | 833 | 469 | 3811 | 41 |
| r1-before | DUX2qkMEQAQ | DONE | 249 | 4863 | 790 | 414 | 3637 | 34 |
| r2-after | DQRNtv2kvpJ | DONE | 45 | 1882 | 537 | 86 | 1190 | 38 |
| r2-after | DX-rrm8BHCr | DONE | 59 | 1434 | 820 | 89 | 466 | 36 |
| r2-after | DUX2qkMEQAQ | DONE | 82 | 1415 | 779 | 84 | 481 | 36 |
| r3-after | DQRNtv2kvpJ | DONE | 44 | 1855 | 541 | 85 | 1159 | 28 |
| r3-after | DX-rrm8BHCr | DONE | 61 | 1585 | 903 | 94 | 521 | 35 |
| r3-after | DUX2qkMEQAQ | DONE | 79 | 1269 | 616 | 88 | 491 | 41 |
| r4-before | DQRNtv2kvpJ | DONE | 38 | 1949 | 566 | 205 | 1106 | 21 |
| r4-before | DX-rrm8BHCr | DONE | 88 | 5078 | 689 | 456 | 3873 | 33 |
| r4-before | DUX2qkMEQAQ | DONE | 142 | 4737 | 709 | 418 | 3581 | 46 |

## 영상별 중앙값 전 → 후 (DONE만)

| 영상 | 건수 전/후 | 자식 CPU | audio | frames | audio+frames |
|---|---|---|---|---|---|
| DQRNtv2kvpJ | 2/2 | 1978 → 1868 (-6%) | 191 → 86 (-55%) | 1073 → 1174 (+9%) | 1264 → 1260 (-0%) |
| DX-rrm8BHCr | 2/2 | 5125 → 1510 (-71%) | 462 → 92 (-80%) | 3842 → 494 (-87%) | 4304 → 585 (-86%) |
| DUX2qkMEQAQ | 2/2 | 4800 → 1342 (-72%) | 416 → 86 (-79%) | 3609 → 486 (-87%) | 4025 → 572 (-86%) |

## 폴백 로그(회차별 줄 수)

| 회차 | 키프레임 → 예전 방식 | 소리 옮기기 실패 |
|---|---|---|
| r1-before | 0 | 0 |
| r2-after | 0 | 0 |
| r3-after | 0 | 0 |
| r4-before | 0 | 0 |

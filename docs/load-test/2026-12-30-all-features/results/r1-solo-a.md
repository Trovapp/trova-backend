# 자동 요약 (analyze_features.py report)

## 기능별 경우(S1 낮은 부하·단독 부하, 느린 순서)

| 경우 | 기능 | 초당 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | p50 ms | p95 ms | p99 ms | 서버 p95 ms | 다시 보냄(성공) | 발생기 | 맥 CPU 최대 | 넘침 | 힙 최대 MiB | GC 멈춤 s | Full GC | 순서 값 | 행 수 변화 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| solo-trip_place_edit-4 | trip_place_edit | 4.0 | 1781 | 1630 | 151 | 0 | 0 | 0 | 2,240 | 3,410 | 3,537 | 3,381 | 0(0) | 정상 | 21 | 0 | 127 | 0.31 | 0 | 맞음 | {"trip_places": 23} |
| solo-trip_edit-4 | trip_edit | 4.0 | 1440 | 1440 | 0 | 0 | 0 | 0 | 1,422 | 2,288 | 2,466 | 2,278 | 0(0) | 정상 | 30 | 0 | 125 | 0.36 | 1 | 맞음 | {} |
| solo-admin_read-5 | admin_read | 5.0 | 300 | 300 | 0 | 0 | 0 | 0 | 150 | 812 | 845 | 779 | 0(0) | 정상 | 21 | 0 | 121 | 0.09 | 0 | 맞음 | {"admin_action_logs": 42} |
| solo-places_read-10 | places_read | 10.0 | 600 | 535 | 65 | 0 | 0 | 0 | 155 | 470 | 5,269 | 456 | 0(0) | 정상 | 19 | 0 | 113 | 0.26 | 1 | 맞음 | {"places": 20} |
| solo-bookmarks-4 | bookmarks | 4.0 | 2040 | 1920 | 120 | 0 | 0 | 0 | 200 | 464 | 533 | 455 | 0(0) | 정상 | 20 | 0 | 118 | 0.14 | 0 | 맞음 | {"places": 4} |
| solo-share-2 | share | 2.0 | 180 | 120 | 60 | 0 | 0 | 0 | 257 | 291 | 439 | 252 | 0(0) | 정상 | 22 | 0 | 134 | 0.28 | 1 | 맞음 | {"saved_places": 16, "processing_jobs": 120, "trip_drafts": 4, "video_analysis_results": 4} |
| solo-places_edit-4 | places_edit | 4.0 | 744 | 744 | 0 | 0 | 0 | 0 | 232 | 269 | 281 | 262 | 0(0) | 정상 | 23 | 0 | 119 | 0.09 | 0 | 맞음 | {"saved_places": -24} |
| solo-trip_read-10 | trip_read | 10.0 | 600 | 600 | 0 | 0 | 0 | 0 | 117 | 234 | 260 | 202 | 0(0) | 정상 | 15 | 0 | 120 | 0.08 | 0 | 맞음 | {} |
| solo-push_reg-4 | push_reg | 4.0 | 960 | 960 | 0 | 0 | 0 | 0 | 170 | 209 | 233 | 196 | 0(0) | 뺌 반복 시작 지연 p99 58ms | 30 | 0 | 113 | 0.07 | 0 | 맞음 | {} |
| solo-push_reg-4-again | push_reg | 4.0 | 960 | 960 | 0 | 0 | 0 | 0 | 170 | 209 | 229 | 196 | 0(0) | 정상 | 18 | 0 | 114 | 0.06 | 0 | 맞음 | {} |
| solo-settings-4 | settings | 4.0 | 1170 | 1170 | 0 | 0 | 0 | 0 | 141 | 205 | 270 | 198 | 0(0) | 정상 | 22 | 0 | 122 | 0.27 | 1 | 맞음 | {"user_consents": 90} |
| solo-home-10 | home | 10.0 | 600 | 540 | 60 | 0 | 0 | 0 | 84 | 159 | 201 | 136 | 0(0) | 정상 | 26 | 0 | 117 | 0.21 | 1 | 맞음 | {} |

## API별(유효한 기능별 경우, 느린 순서)

| API | 경우 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | 상태 코드 | p50 ms | p95 ms |
|---|---|---|---|---|---|---|---|---|---|---|
| `GET /api/saved-places/{id}/details` | solo-places_read-10 | 75 | 10 | 65 | 0 | 0 | 0 | {"404": 65, "200": 10} | 466 | 6,678 |
| `POST /api/trip-places/insert` | solo-trip_place_edit-4 | 187 | 179 | 8 | 0 | 0 | 0 | {"200": 179, "409": 8} | 2,351 | 3,507 |
| `POST /api/trips/{tripId}/days/{day}/places` | solo-trip_place_edit-4 | 240 | 187 | 53 | 0 | 0 | 0 | {"200": 187, "409": 53} | 2,318 | 3,495 |
| `POST /api/trip-places/{id}/replace` | solo-trip_place_edit-4 | 187 | 178 | 9 | 0 | 0 | 0 | {"200": 178, "409": 9} | 2,235 | 3,419 |
| `PATCH /api/trip-places/{id}/order` | solo-trip_place_edit-4 | 187 | 184 | 3 | 0 | 0 | 0 | {"200": 184, "409": 3} | 2,178 | 3,409 |
| `POST /api/trips/{tripId}/days/{day}/video-places` | solo-trip_place_edit-4 | 240 | 187 | 53 | 0 | 0 | 0 | {"409": 53, "200": 187} | 2,294 | 3,390 |
| `DELETE /api/trip-places/{id}` | solo-trip_place_edit-4 | 553 | 530 | 23 | 0 | 0 | 0 | {"204": 530, "409": 23} | 2,115 | 3,305 |
| `PATCH /api/trip-places/{id}/details` | solo-trip_place_edit-4 | 187 | 185 | 2 | 0 | 0 | 0 | {"200": 185, "409": 2} | 2,125 | 3,264 |
| `GET /api/places` | solo-trip_place_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,956 | 3,110 |
| `DELETE /api/trips/{id}` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 1,744 | 2,495 |
| `PATCH /api/trips/{id}/dates` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,534 | 2,329 |
| `PATCH /api/trips/{id}/title` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,383 | 2,164 |
| `POST /api/trips/{tripId}/days/{day}/optimize-route` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,312 | 2,127 |
| `POST /api/trips/{tripId}/days/{day}/restore` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,309 | 2,107 |
| `POST /api/trips` | solo-trip_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 1,254 | 2,039 |
| `GET /api/admin/dashboard/funnel` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 822 | 891 |
| `POST /api/bookmarks` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 334 | 768 |
| `GET /api/admin/users/{id}` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 484 | 510 |
| `POST /api/bookmarks/saved-place` | solo-bookmarks-4 | 240 | 120 | 120 | 0 | 0 | 0 | {"422": 120, "200": 120} | 461 | 500 |
| `GET /api/admin/users` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 286 | 314 |
| `POST /api/shares` | solo-share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"202": 120} | 266 | 300 |
| `GET /api/admin/dashboard/summary` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 252 | 298 |
| `GET /api/places/videos/{jobId}/trip` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 256 | 293 |
| `GET /api/places/videos/{jobId}/analysis-result` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 241 | 282 |
| `GET /api/admin/dashboard/usage` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 250 | 281 |
| `PATCH /api/places/{id}/location` | solo-places_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 239 | 275 |
| `POST /api/me/consents` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 170 | 270 |
| `GET /api/admin/dashboard/pipeline` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 250 | 269 |
| `GET /api/trip-places/{id}/details` | solo-trip_read-10 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 219 | 258 |
| `PATCH /api/places/{id}/order` | solo-places_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 192 | 249 |
| `DELETE /api/places/{id}` | solo-places_edit-4 | 24 | 24 | 0 | 0 | 0 | 0 | {"204": 24} | 206 | 245 |
| `PATCH /api/places/{id}/day` | solo-places_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 207 | 242 |
| `POST /api/push/expo-tokens` | solo-push_reg-4-again | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 183 | 221 |
| `DELETE /api/bookmarks/folders/{id}` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 203 | 220 |
| `DELETE /api/bookmarks/{id}` | solo-bookmarks-4 | 360 | 360 | 0 | 0 | 0 | 0 | {"204": 360} | 203 | 218 |
| `POST /api/notifications/{id}/dismiss` | solo-settings-4 | 150 | 150 | 0 | 0 | 0 | 0 | {"204": 150} | 203 | 213 |
| `POST /api/push/subscriptions` | solo-push_reg-4-again | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 172 | 206 |
| `GET /api/places/videos/{jobId}/history/{resultId}` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 160 | 203 |
| `GET /api/me/analytics-consent [expectedRevision]` | solo-home-10 | 60 | 0 | 60 | 0 | 0 | 0 | {"409": 60} | 153 | 201 |
| `PATCH /api/bookmarks/{id}` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 170 | 194 |
| `GET /api/admin/dashboard/ai` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 154 | 185 |
| `GET /api/places/videos/{jobId}/history` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 150 | 183 |
| `GET /api/me/consents` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 169 | 183 |
| `DELETE /api/push/expo-tokens` | solo-push_reg-4-again | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 139 | 171 |
| `DELETE /api/push/subscriptions` | solo-push_reg-4-again | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 139 | 171 |
| `DELETE /api/me/analytics-consent` | solo-settings-4 | 60 | 60 | 0 | 0 | 0 | 0 | {"204": 60} | 138 | 170 |
| `GET /api/trips/{id}/members` | solo-trip_read-10 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 122 | 167 |
| `GET /api/admin/dashboard/server` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 140 | 166 |
| `GET /api/me/consents` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 119 | 164 |
| `GET /api/share-key` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 119 | 158 |
| `GET /api/trips` | solo-trip_read-10 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 105 | 156 |
| `PUT /api/me/analytics-consent` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 138 | 156 |
| `DELETE /api/share-key` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"204": 240} | 137 | 154 |
| `POST /api/share-key` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 138 | 151 |
| `GET /api/trips/{id}` | solo-trip_read-10 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 98 | 151 |
| `DELETE /api/places/pending/{jobId}` | solo-share-2 | 60 | 0 | 60 | 0 | 0 | 0 | {"409": 60} | 138 | 150 |
| `GET /api/admin/actions` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 114 | 143 |
| `GET /api/places/{id}` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 106 | 141 |
| `GET /api/trips/{id}/share-link` | solo-trip_read-10 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 90 | 135 |
| `GET /api/admin/ai-metrics` | solo-admin_read-5 | 22 | 22 | 0 | 0 | 0 | 0 | {"200": 22} | 115 | 128 |
| `GET /api/notifications` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 89 | 128 |
| `GET /api/places` | solo-places_edit-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 67 | 127 |
| `POST /api/bookmarks/folders` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 105 | 126 |
| `GET /api/trip-drafts/auto` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 85 | 120 |
| `GET /api/me/analytics-consent` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 84 | 119 |
| `GET /api/places` | solo-places_read-10 | 223 | 223 | 0 | 0 | 0 | 0 | {"200": 223} | 74 | 118 |
| `GET /api/places/pending` | solo-places_read-10 | 75 | 75 | 0 | 0 | 0 | 0 | {"200": 75} | 70 | 116 |
| `GET /api/places/pending` | solo-share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 74 | 108 |
| `GET /api/bookmarks` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 55 | 104 |
| `GET /api/admin/analytics/status` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 58 | 101 |
| `GET /api/admin/analytics/server/status` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 68 | 99 |
| `GET /api/me/analytics-consent` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 52 | 97 |
| `GET /api/admin/analytics/server` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 56 | 94 |
| `GET /api/auth/me` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 54 | 94 |
| `GET /api/bookmarks/folders` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 73 | 92 |
| `GET /api/admin/analytics/dashboard` | solo-admin_read-5 | 21 | 21 | 0 | 0 | 0 | 0 | {"200": 21} | 64 | 89 |
| `GET /api/users/me` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 54 | 84 |
| `GET /api/push/public-key` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 54 | 83 |
| `GET /api/places` | solo-bookmarks-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 47 | 75 |
| `GET /api/notifications` | solo-settings-4 | 240 | 240 | 0 | 0 | 0 | 0 | {"200": 240} | 41 | 54 |
| `GET /api/booking-links` | solo-home-10 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 18 | 38 |

시험 짝이 있는 API 114개 중 유효한 경우에서 응답을 받은 API 74개.

응답 기록이 없는 API: `POST /api/places/videos/{jobId}/days/{day}/optimize-route`, `POST /api/places/videos/{jobId}/itinerary`, `POST /api/places/videos/{jobId}/confirm-trip`, `GET /api/trips/{tripId}/replan/{jobId}`, `GET /api/places/search`, `GET /api/places/{id}/details`, `POST /api/recommendations`, `GET /api/trip-places/{id}/alternatives`, `GET /api/trips/{tripId}/days/{day}/gap-recommendations`, `POST /api/trips/{tripId}/days/{day}/weather-check`, `GET /api/places/{id}/photos`, `GET /api/trip-places/{id}/photos`, `GET /api/saved-places/{id}/photos`, `POST /api/trips/{id}/share-link`, `POST /api/trips/{id}/share-link/rotate`, `DELETE /api/trips/{id}/share-link`, `GET /api/public/trips/{token}`, `POST /api/public/trips/{token}/copy`, `POST /api/public/trips/{token}/join`, `DELETE /api/trips/{id}/members/{userId}`, `POST /api/trips/{id}/events/ticket`, `GET /api/trips/{id}/events [sse]`, `POST /api/conversations/{sessionId}/messages`, `POST /api/conversations/{sessionId}/messages/stream [sse]`, `DELETE /api/conversations/{sessionId}`, `POST /api/trip-drafts`, `POST /api/trip-drafts/replay`, `GET /api/trip-drafts/{id}`, `POST /api/trip-drafts/{id}/answer`, `POST /api/trip-drafts/{id}/approve`, `POST /api/trip-drafts/{id}/dismiss`, `POST /api/trips/{tripId}/replan`, `POST /api/admin/actions/{action}/preview`, `POST /api/admin/actions/{action}/execute`, `POST /api/admin/push/test`, `POST /api/admin/backfill-embeddings`, `POST /api/admin/logout`, `POST /api/auth/exchange`, `POST /api/auth/web-exchange`, `DELETE /api/users/me`

## 바깥 호출(M3)

- 가짜 외부 API 호출 수(띄운 직후 → 내리기 전): `{"png_bytes_full": 501395, "png_bytes_thumb": 34593}` → `{"png_bytes_full": 501395, "png_bytes_thumb": 34593, "google_searchText": 195, "google_details": 2, "gemini_summary": 2, "gemini_batch_embed": 16, "kakao_keyword": 24}`
- 바깥으로 나가려 한 연결(egress-watch): 0건 {}
- 앱이 찾은 이름(DNS): {}

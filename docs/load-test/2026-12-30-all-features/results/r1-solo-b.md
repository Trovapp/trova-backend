# 자동 요약 (analyze_features.py report)

## 기능별 경우(S1 낮은 부하·단독 부하, 느린 순서)

| 경우 | 기능 | 초당 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | p50 ms | p95 ms | p99 ms | 서버 p95 ms | 다시 보냄(성공) | 발생기 | 맥 CPU 최대 | 넘침 | 힙 최대 MiB | GC 멈춤 s | Full GC | 순서 값 | 행 수 변화 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| solo-chat-2 | chat | 2.0 | 240 | 240 | 0 | 0 | 0 | 0 | 163 | 13,625 | 13,721 | 13,585 | 0(0) | 정상 | 17 | 0 | 136 | 0.31 | 1 | 맞음 | {} |
| solo-sse-2 | sse | 2.0 | 240 | 240 | 0 | 0 | 0 | 0 | 143 | 10,002 | 10,002 | 67 | 0(0) | 정상 | 24 | 0 | 136 | 0.41 | 1 | 맞음 | {"trip_drafts": 27} |
| solo-search-2 | search | 2.0 | 120 | 120 | 0 | 0 | 0 | 0 | 519 | 7,623 | 8,119 | 7,599 | 0(0) | 정상 | 15 | 0 | 110 | 0.07 | 0 | 맞음 | {"places": 61} |
| solo-photos-2 | photos | 2.0 | 120 | 110 | 0 | 10 | 0 | 0 | 314 | 2,183 | 2,191 | 2,133 | 10(10) | 정상 | 27 | 0 | 120 | 0.10 | 0 | 맞음 | {"places": 2} |
| solo-trip_share-2 | trip_share | 2.0 | 840 | 840 | 0 | 0 | 0 | 0 | 362 | 893 | 925 | 1,044 | 0(0) | 정상 | 21 | 0 | 112 | 0.39 | 2 | 맞음 | {"trip_share_links": 240} |
| solo-alternatives-2 | alternatives | 2.0 | 120 | 120 | 0 | 0 | 0 | 0 | 495 | 874 | 1,135 | 833 | 0(0) | 정상 | 30 | 0 | 112 | 0.22 | 1 | 맞음 | {} |
| solo-video_plan-2 | video_plan | 2.0 | 280 | 227 | 10 | 43 | 0 | 0 | 325 | 509 | 2,087 | 516 | 43(11) | 정상 | 20 | 0 | 110 | 0.07 | 0 | 맞음 | {} |
| solo-drafts-2 | drafts | 2.0 | 1289 | 1230 | 59 | 0 | 0 | 0 | 77 | 294 | 515 | 274 | 0(0) | 정상 | 32 | 0 | 133 | 0.15 | 0 | 맞음 | {"trip_drafts": 46} |
| solo-admin_write-1 | admin_write | 1.0 | 100 | 100 | 0 | 0 | 0 | 0 | 202 | 272 | 299 | 263 | 0(0) | 정상 | 18 | 0 | 133 | 0.07 | 0 | 맞음 | {"admin_action_logs": 60} |
| solo-replan-2 | replan | 2.0 | 180 | 120 | 60 | 0 | 0 | 0 | 138 | 232 | 246 | 208 | 0(0) | 정상 | 22 | 0 | 133 | 0.08 | 0 | 맞음 | {"trip_replan_jobs": 60} |
| solo-auth_exchange-2 | auth_exchange | 2.0 | 120 | 0 | 120 | 0 | 0 | 0 | 20 | 64 | 126 | 36 | 0(0) | 정상 | 20 | 0 | 134 | 0.07 | 0 | 맞음 | {} |

## API별(유효한 기능별 경우, 느린 순서)

| API | 경우 | 요청 | 성공 | 4xx | 503 | 5xx | 응답 없음 | 상태 코드 | p50 ms | p95 ms |
|---|---|---|---|---|---|---|---|---|---|---|
| `POST /api/conversations/{sessionId}/messages` | solo-chat-2 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 13,546 | 13,704 |
| `POST /api/recommendations` | solo-search-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 524 | 8,105 |
| `POST /api/conversations/{sessionId}/messages/stream [sse]` | solo-chat-2 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 7,370 | 7,459 |
| `GET /api/places/{id}/details` | solo-search-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 275 | 7,126 |
| `DELETE /api/trips/{id}` | solo-video_plan-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"204": 40} | 398 | 2,803 |
| `GET /api/places/{id}/photos` | solo-photos-2 | 40 | 30 | 0 | 10 | 0 | 0 | {"200": 30, "503": 10} | 248 | 2,190 |
| `POST /api/places/videos/{jobId}/confirm-trip` | solo-video_plan-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 411 | 2,087 |
| `DELETE /api/trips/{id}` | solo-drafts-2 | 1 | 1 | 0 | 0 | 0 | 0 | {"204": 1} | 1,342 | 1,342 |
| `DELETE /api/trips/{id}` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"204": 120} | 1,050 | 1,125 |
| `POST /api/public/trips/{token}/copy` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"201": 120} | 891 | 979 |
| `GET /api/trip-places/{id}/alternatives` | solo-alternatives-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 495 | 958 |
| `GET /api/trips/{tripId}/days/{day}/gap-recommendations` | solo-alternatives-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 747 | 899 |
| `GET /api/saved-places/{id}/photos` | solo-photos-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 585 | 633 |
| `GET /api/places/search` | solo-search-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 503 | 566 |
| `POST /api/trip-drafts` | solo-drafts-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"202": 120} | 298 | 519 |
| `POST /api/places/videos/{jobId}/itinerary` | solo-video_plan-2 | 120 | 67 | 10 | 43 | 0 | 0 | {"202": 67, "404": 10, "503": 43} | 416 | 513 |
| `POST /api/public/trips/{token}/join` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 396 | 464 |
| `POST /api/trips/{id}/share-link` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"201": 120} | 352 | 429 |
| `DELETE /api/trips/{id}/members/{userId}` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"204": 120} | 332 | 400 |
| `POST /api/trips/{id}/share-link/rotate` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 365 | 383 |
| `DELETE /api/trips/{id}/share-link` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"204": 120} | 334 | 370 |
| `GET /api/trip-places/{id}/photos` | solo-photos-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 294 | 335 |
| `POST /api/admin/actions/{action}/execute` | solo-admin_write-1 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 229 | 278 |
| `POST /api/admin/push/test` | solo-admin_write-1 | 20 | 20 | 0 | 0 | 0 | 0 | {"200": 20} | 218 | 261 |
| `POST /api/trips/{tripId}/days/{day}/weather-check` | solo-alternatives-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 223 | 261 |
| `POST /api/trips/{tripId}/replan` | solo-replan-2 | 120 | 60 | 60 | 0 | 0 | 0 | {"202": 60, "400": 60} | 176 | 237 |
| `GET /api/public/trips/{token}` | solo-trip_share-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 205 | 219 |
| `POST /api/trip-drafts/{id}/dismiss` | solo-drafts-2 | 60 | 60 | 0 | 0 | 0 | 0 | {"204": 60} | 173 | 208 |
| `POST /api/trip-drafts/replay` | solo-drafts-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 171 | 204 |
| `POST /api/admin/actions/{action}/preview` | solo-admin_write-1 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 178 | 202 |
| `POST /api/places/videos/{jobId}/days/{day}/optimize-route` | solo-video_plan-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 172 | 195 |
| `POST /api/trip-drafts/{id}/approve` | solo-drafts-2 | 60 | 1 | 59 | 0 | 0 | 0 | {"409": 59, "200": 1} | 141 | 172 |
| `GET /api/trips/{tripId}/replan/{jobId}` | solo-replan-2 | 60 | 60 | 0 | 0 | 0 | 0 | {"200": 60} | 138 | 148 |
| `GET /api/places` | solo-photos-2 | 40 | 40 | 0 | 0 | 0 | 0 | {"200": 40} | 125 | 142 |
| `GET /api/trip-drafts/{id}` | solo-drafts-2 | 929 | 929 | 0 | 0 | 0 | 0 | {"200": 929} | 73 | 107 |
| `POST /api/trips/{id}/events/ticket` | solo-sse-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 82 | 101 |
| `DELETE /api/conversations/{sessionId}` | solo-chat-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"204": 120} | 42 | 85 |
| `GET /api/trips/{id}/events [sse]` | solo-sse-2 | 120 | 120 | 0 | 0 | 0 | 0 | {"200": 120} | 71 | 82 |
| `POST /api/auth/web-exchange` | solo-auth_exchange-2 | 60 | 0 | 60 | 0 | 0 | 0 | {"400": 9, "429": 51} | 21 | 67 |
| `POST /api/auth/exchange` | solo-auth_exchange-2 | 60 | 0 | 60 | 0 | 0 | 0 | {"400": 8, "429": 52} | 20 | 64 |

시험 짝이 있는 API 114개 중 유효한 경우에서 응답을 받은 API 38개.

응답 기록이 없는 API: `GET /api/auth/me`, `GET /api/users/me`, `GET /api/me/analytics-consent`, `GET /api/me/analytics-consent [expectedRevision]`, `GET /api/me/consents`, `GET /api/notifications`, `GET /api/trip-drafts/auto`, `GET /api/booking-links`, `GET /api/share-key`, `GET /api/push/public-key`, `GET /api/places/pending`, `GET /api/places/{id}`, `GET /api/places/videos/{jobId}/analysis-result`, `GET /api/places/videos/{jobId}/history`, `GET /api/places/videos/{jobId}/history/{resultId}`, `GET /api/places/videos/{jobId}/trip`, `GET /api/saved-places/{id}/details`, `PATCH /api/places/{id}/day`, `PATCH /api/places/{id}/order`, `PATCH /api/places/{id}/location`, `DELETE /api/places/{id}`, `DELETE /api/places/pending/{jobId}`, `POST /api/shares`, `GET /api/trips`, `GET /api/trips/{id}`, `GET /api/trips/{id}/members`, `GET /api/trips/{id}/share-link`, `GET /api/trip-places/{id}/details`, `POST /api/trips`, `PATCH /api/trips/{id}/dates`, `PATCH /api/trips/{id}/title`, `POST /api/trips/{tripId}/days/{day}/optimize-route`, `POST /api/trips/{tripId}/days/{day}/restore`, `POST /api/trips/{tripId}/days/{day}/places`, `POST /api/trips/{tripId}/days/{day}/video-places`, `POST /api/trip-places/insert`, `POST /api/trip-places/{id}/replace`, `DELETE /api/trip-places/{id}`, `PATCH /api/trip-places/{id}/order`, `PATCH /api/trip-places/{id}/details`, `GET /api/bookmarks`, `POST /api/bookmarks`, `DELETE /api/bookmarks/{id}`, `PATCH /api/bookmarks/{id}`, `GET /api/bookmarks/folders`, `POST /api/bookmarks/folders`, `DELETE /api/bookmarks/folders/{id}`, `POST /api/bookmarks/saved-place`, `PUT /api/me/analytics-consent`, `DELETE /api/me/analytics-consent`, `POST /api/me/consents`, `POST /api/notifications/{id}/dismiss`, `POST /api/share-key`, `DELETE /api/share-key`, `POST /api/push/expo-tokens`, `DELETE /api/push/expo-tokens`, `POST /api/push/subscriptions`, `DELETE /api/push/subscriptions`, `POST /api/trip-drafts/{id}/answer`, `GET /api/admin/actions`, `GET /api/admin/ai-metrics`, `GET /api/admin/analytics/dashboard`, `GET /api/admin/analytics/server`, `GET /api/admin/analytics/server/status`, `GET /api/admin/analytics/status`, `GET /api/admin/dashboard/ai`, `GET /api/admin/dashboard/funnel`, `GET /api/admin/dashboard/pipeline`, `GET /api/admin/dashboard/server`, `GET /api/admin/dashboard/summary`, `GET /api/admin/dashboard/usage`, `GET /api/admin/users`, `GET /api/admin/users/{id}`, `POST /api/admin/backfill-embeddings`, `POST /api/admin/logout`, `DELETE /api/users/me`

## 바깥 호출(M3)

- 가짜 외부 API 호출 수(띄운 직후 → 내리기 전): `{"png_bytes_full": 501395, "png_bytes_thumb": 34593}` → `{"png_bytes_full": 501395, "png_bytes_thumb": 34593, "gemini_itinerary": 78, "google_searchText": 604, "google_searchNearby": 360, "gemini_tag": 18, "google_details": 20, "gemini_summary": 20, "gemini_batch_embed": 18, "kakao_keyword": 10, "kakao_image_search": 10, "image_full": 80, "gemini_unknown": 10, "gemini_generate": 10, "gemini_chat_tool": 120, "gemini_embed": 120, "gemini_chat_text": 120, "gemini_draft": 12}`
- 바깥으로 나가려 한 연결(egress-watch): 0건 {}
- 앱이 찾은 이름(DNS): {}

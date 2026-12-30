# API 목록과 시험 짝 (자동 생성, 고치지 말 것)

`python tools/extract_apis.py --check tools/catalog.json`이 통과한 뒤 `python tools/render_catalog.py > api-catalog.md`로 만든다.
시험 표시: S1 낮은 부하, solo 기능별 단독 부하, mix 섞은 사용자 흐름(S2·S4), S3 쓰기 순간 몰림, analysis 동시 영상 분석.

코드 API 117개 = 시험 짝 114개 + 뺌 3개

## 홈 진입(읽기) (`home`, 10개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/auth/me` | S1 solo mix | AuthController.me |
| `GET /api/users/me` | S1 solo mix | UsersController.me |
| `GET /api/me/analytics-consent` | S1 solo mix | AnalyticsConsentController.get |
| `GET /api/me/analytics-consent [expectedRevision]` | S1 solo mix | AnalyticsConsentController.checkBatch |
| `GET /api/me/consents` | S1 solo mix | ConsentController.get |
| `GET /api/notifications` | S1 solo mix | NotificationController.list |
| `GET /api/trip-drafts/auto` | S1 solo mix | TripDraftController.autoDrafts |
| `GET /api/booking-links` | S1 solo mix | BookingLinksController.bookingLinks |
| `GET /api/share-key` | S1 solo mix | ShareKeyController.status |
| `GET /api/push/public-key` | S1 solo mix | PushController.publicKey |

## 저장 장소·분석 결과 보기 (`places_read`, 8개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/places` | S1 solo mix | PlacesController.list |
| `GET /api/places/pending` | S1 solo mix | PlacesController.pending |
| `GET /api/places/{id}` | S1 solo mix | PlacesController.get |
| `GET /api/places/videos/{jobId}/analysis-result` | S1 solo mix | AnalysisResultController.get |
| `GET /api/places/videos/{jobId}/history` | S1 solo mix | PlacesController.history |
| `GET /api/places/videos/{jobId}/history/{resultId}` | S1 solo mix | PlacesController.historyResult |
| `GET /api/places/videos/{jobId}/trip` | S1 solo mix | TripController.getVideoTrip |
| `GET /api/saved-places/{id}/details` | S1 solo mix | TripController.savedPlaceDetails |

## 저장 장소 편집 (`places_edit`, 4개)

| API | 시험 | 위치 |
|---|---|---|
| `PATCH /api/places/{id}/day` | S1 solo mix S3 | PlacesController.moveDay |
| `PATCH /api/places/{id}/order` | S1 solo mix S3 | PlacesController.reorder |
| `PATCH /api/places/{id}/location` | S1 solo mix | PlacesController.relocate |
| `DELETE /api/places/{id}` | S1 solo | PlacesController.delete |

## 영상 장소로 일정 만들기 (`video_plan`, 3개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/places/videos/{jobId}/days/{day}/optimize-route` | S1 solo mix | PlacesController.optimizeRoute |
| `POST /api/places/videos/{jobId}/itinerary` | S1 solo mix | PlacesController.generateItinerary |
| `POST /api/places/videos/{jobId}/confirm-trip` | S1 solo | TripController.confirmTrip |

## 영상 분석 시작 (`share`, 2개)

| API | 시험 | 위치 |
|---|---|---|
| `DELETE /api/places/pending/{jobId}` | S1 solo mix | PlacesController.deletePendingJob |
| `POST /api/shares` | S1 solo analysis mix S4 | SharesController.create |

## 여행 목록·상세 보기 (`trip_read`, 5개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/trips` | S1 solo mix | TripController.listTrips |
| `GET /api/trips/{id}` | S1 solo mix | TripController.getTrip |
| `GET /api/trips/{id}/members` | S1 solo mix | TripMemberController.list |
| `GET /api/trips/{id}/share-link` | S1 solo mix | TripShareLinkController.getShareLink |
| `GET /api/trip-places/{id}/details` | S1 solo mix | TripController.tripPlaceDetails |

## 여행 만들기·고치기 (`trip_edit`, 6개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/trips` | S1 solo mix S3 | TripController.createTrip |
| `DELETE /api/trips/{id}` | S1 solo mix S3 | TripController.deleteTrip |
| `PATCH /api/trips/{id}/dates` | S1 solo mix | TripController.setTripDates |
| `PATCH /api/trips/{id}/title` | S1 solo mix S3 | TripController.renameTrip |
| `POST /api/trips/{tripId}/days/{day}/optimize-route` | S1 solo mix | TripController.optimizeRoute |
| `POST /api/trips/{tripId}/days/{day}/restore` | S1 solo mix | TripController.restoreDay |

## 여행 장소 고치기 (`trip_place_edit`, 7개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/trips/{tripId}/days/{day}/places` | S1 solo mix S3 | TripController.addPlace |
| `POST /api/trips/{tripId}/days/{day}/video-places` | S1 solo mix | TripController.addVideoPlace |
| `POST /api/trip-places/insert` | S1 solo mix S3 | TripController.insertPlace |
| `POST /api/trip-places/{id}/replace` | S1 solo mix | TripController.replacePlace |
| `DELETE /api/trip-places/{id}` | S1 solo mix S3 | TripController.removePlace |
| `PATCH /api/trip-places/{id}/order` | S1 solo mix S3 | TripController.reorderPlace |
| `PATCH /api/trip-places/{id}/details` | S1 solo mix S3 | TripController.updateDetails |

## 장소 검색·상세·근처 추천 (`search`, 3개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/places/search` | S1 solo mix | RecommendationController.search |
| `GET /api/places/{id}/details` | S1 solo mix | RecommendationController.details |
| `POST /api/recommendations` | S1 solo mix | RecommendationController.recommend |

## 대안 찾기·빈 시간 추천·날씨 확인 (`alternatives`, 3개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/trip-places/{id}/alternatives` | S1 solo mix | TripController.findAlternatives |
| `GET /api/trips/{tripId}/days/{day}/gap-recommendations` | S1 solo mix | TripController.gapRecommendations |
| `POST /api/trips/{tripId}/days/{day}/weather-check` | S1 solo mix | TripController.weatherCheck |

## 장소 사진 (`photos`, 3개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/places/{id}/photos` | S1 solo mix | PlacePhotoController.placePhotos |
| `GET /api/trip-places/{id}/photos` | S1 solo mix | PlacePhotoController.tripPlacePhotos |
| `GET /api/saved-places/{id}/photos` | S1 solo mix | PlacePhotoController.savedPlacePhotos |

## 북마크 (`bookmarks`, 8개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/bookmarks` | S1 solo mix | BookmarkController.list |
| `POST /api/bookmarks` | S1 solo mix S3 | BookmarkController.create |
| `DELETE /api/bookmarks/{id}` | S1 solo mix S3 | BookmarkController.delete |
| `PATCH /api/bookmarks/{id}` | S1 solo mix | BookmarkController.move |
| `GET /api/bookmarks/folders` | S1 solo mix | BookmarkController.listFolders |
| `POST /api/bookmarks/folders` | S1 solo mix | BookmarkController.createFolder |
| `DELETE /api/bookmarks/folders/{id}` | S1 solo mix | BookmarkController.deleteFolder |
| `POST /api/bookmarks/saved-place` | S1 solo mix | BookmarkController.createFromSavedPlace |

## 동의·알림·공유 키 (`settings`, 6개)

| API | 시험 | 위치 |
|---|---|---|
| `PUT /api/me/analytics-consent` | S1 solo mix | AnalyticsConsentController.put |
| `DELETE /api/me/analytics-consent` | S1 solo | AnalyticsConsentController.delete |
| `POST /api/me/consents` | S1 solo mix | ConsentController.record |
| `POST /api/notifications/{id}/dismiss` | S1 solo mix | NotificationController.dismiss |
| `POST /api/share-key` | S1 solo | ShareKeyController.issue |
| `DELETE /api/share-key` | S1 solo | ShareKeyController.revoke |

## 푸시 등록 (`push_reg`, 4개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/push/expo-tokens` | S1 solo mix | ExpoPushTokenController.register |
| `DELETE /api/push/expo-tokens` | S1 solo | ExpoPushTokenController.unregister |
| `POST /api/push/subscriptions` | S1 solo mix | PushController.subscribe |
| `DELETE /api/push/subscriptions` | S1 solo | PushController.unsubscribe |

## 여행 공유 링크·참여·멤버 (`trip_share`, 7개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/trips/{id}/share-link` | S1 solo mix | TripShareLinkController.createShareLink |
| `POST /api/trips/{id}/share-link/rotate` | S1 solo | TripShareLinkController.rotate |
| `DELETE /api/trips/{id}/share-link` | S1 solo | TripShareLinkController.revokeShareLink |
| `GET /api/public/trips/{token}` | S1 solo mix | TripShareLinkController.getPublicTrip |
| `POST /api/public/trips/{token}/copy` | S1 solo | TripShareLinkController.copyPublicTrip |
| `POST /api/public/trips/{token}/join` | S1 solo mix | TripMemberController.join |
| `DELETE /api/trips/{id}/members/{userId}` | S1 solo | TripMemberController.remove |

## 실시간 갱신(SSE) (`sse`, 2개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/trips/{id}/events/ticket` | S1 solo mix | TripEventsController.ticket |
| `GET /api/trips/{id}/events [sse]` | S1 solo mix | TripEventsController.open |

## 대화(Gemini) (`chat`, 3개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/conversations/{sessionId}/messages` | S1 solo mix | ConversationController.sendMessage |
| `POST /api/conversations/{sessionId}/messages/stream [sse]` | S1 solo mix | ConversationController.streamMessage |
| `DELETE /api/conversations/{sessionId}` | S1 solo mix | ConversationController.endSession |

## 일정 초안(Gemini) (`drafts`, 6개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/trip-drafts` | S1 solo mix | TripDraftController.create |
| `POST /api/trip-drafts/replay` | S1 solo | TripDraftController.replay |
| `GET /api/trip-drafts/{id}` | S1 solo mix | TripDraftController.get |
| `POST /api/trip-drafts/{id}/answer` | S1 solo | TripDraftController.answer |
| `POST /api/trip-drafts/{id}/approve` | S1 solo | TripDraftController.approve |
| `POST /api/trip-drafts/{id}/dismiss` | S1 solo | TripDraftController.dismiss |

## 일정 재구성 (`replan`, 2개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/trips/{tripId}/replan/{jobId}` | S1 solo mix | TripReplanController.status |
| `POST /api/trips/{tripId}/replan` | S1 solo mix | TripReplanController.replan |

## 관리자 화면 읽기 (`admin_read`, 14개)

| API | 시험 | 위치 |
|---|---|---|
| `GET /api/admin/actions` | S1 solo mix | AdminActionsController.logs |
| `GET /api/admin/ai-metrics` | S1 solo mix | AdminMetricsController.aiMetrics |
| `GET /api/admin/analytics/dashboard` | S1 solo | AdminAnalyticsController.dashboard |
| `GET /api/admin/analytics/server` | S1 solo | AdminAnalyticsController.server |
| `GET /api/admin/analytics/server/status` | S1 solo | AdminAnalyticsController.serverStatus |
| `GET /api/admin/analytics/status` | S1 solo | AdminAnalyticsController.status |
| `GET /api/admin/dashboard/ai` | S1 solo mix | AdminDashboardController.ai |
| `GET /api/admin/dashboard/funnel` | S1 solo mix | AdminDashboardController.funnel |
| `GET /api/admin/dashboard/pipeline` | S1 solo mix | AdminDashboardController.pipeline |
| `GET /api/admin/dashboard/server` | S1 solo mix | AdminDashboardController.server |
| `GET /api/admin/dashboard/summary` | S1 solo mix | AdminDashboardController.summary |
| `GET /api/admin/dashboard/usage` | S1 solo mix | AdminDashboardController.usage |
| `GET /api/admin/users` | S1 solo mix | AdminUsersController.search |
| `GET /api/admin/users/{id}` | S1 solo mix | AdminUsersController.detail |

## 관리자 조치 (`admin_write`, 5개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/admin/actions/{action}/preview` | S1 solo | AdminActionsController.preview |
| `POST /api/admin/actions/{action}/execute` | S1 solo | AdminActionsController.execute |
| `POST /api/admin/push/test` | S1 solo | AdminPushController.test |
| `POST /api/admin/backfill-embeddings` | S1 | AdminMetricsController.backfillEmbeddings |
| `POST /api/admin/logout` | S1 | AdminLogoutController.logout |

## 로그인 코드 교환 (`auth_exchange`, 2개)

| API | 시험 | 위치 |
|---|---|---|
| `POST /api/auth/exchange` | S1 | AuthController.exchange |
| `POST /api/auth/web-exchange` | S1 | AuthController.webExchange |

## 계정 탈퇴 (`withdraw`, 1개)

| API | 시험 | 위치 |
|---|---|---|
| `DELETE /api/users/me` | S1 | UsersController.withdraw |

## 뺀 API

| API | 까닭 |
|---|---|
| `ANY /${spring.web.error.path:${error.path:/error}}` | 오류 응답을 만드는 내부 경로(다른 요청이 실패할 때 서버가 넘김). 직접 부르는 기능이 아니고, 4xx·5xx가 난 요청에서 함께 지나간다 |
| `GET /api/_test/fail` | 경보 확인용 시험 경로. 운영 기본값에서 꺼져 있어 404만 돌려준다(사용자 기능 아님) |
| `GET /api/_test/slow` | 경보 확인용 시험 경로. 운영 기본값에서 꺼져 있어 404만 돌려준다(사용자 기능 아님) |

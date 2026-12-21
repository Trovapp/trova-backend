package com.trova.backend.controller;

import com.trova.backend.service.TripAccess;
import com.trova.backend.service.TripMembershipService;
import com.trova.backend.service.DailyQuotaService;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.TransportMode;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.photo.KoreaRegion;
import com.trova.backend.pipeline.ReviewSummary;
import com.trova.backend.recommendation.AlternativeFinderService;
import com.trova.backend.recommendation.AlternativeCandidate;
import com.trova.backend.recommendation.AlternativeFilter;
import com.trova.backend.recommendation.GapRecommendationService;
import com.trova.backend.recommendation.PlaceReviewService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripDetailHeader;
import com.trova.backend.repository.TripDetailRow;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.service.CurrentUserService;
import com.trova.backend.service.TripService;
import com.trova.backend.service.WeatherRecoveryService;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
public class TripController {

    private static final Set<String> VALID_DIRECTIONS = Set.of("UP", "DOWN");

    private final UserListReads listReads;
    private final CurrentUserService currentUserService;
    private final DailyQuotaService dailyQuotaService;
    private final ProcessingJobRepository processingJobRepository;
    private final SavedPlaceRepository savedPlaceRepository;
    private final TripService tripService;
    private final ItineraryRepository itineraryRepository;
    private final TripRepository tripRepository;
    private final TripPlaceRepository tripPlaceRepository;
    private final WeatherRecoveryService weatherRecoveryService;
    private final PlaceReviewService placeReviewService;
    private final AlternativeFinderService alternativeFinderService;
    private final GapRecommendationService gapRecommendationService;

    public TripController(
            CurrentUserService currentUserService,
            ProcessingJobRepository processingJobRepository,
            SavedPlaceRepository savedPlaceRepository,
            TripService tripService,
            ItineraryRepository itineraryRepository,
            TripRepository tripRepository,
            TripPlaceRepository tripPlaceRepository,
            WeatherRecoveryService weatherRecoveryService,
            PlaceReviewService placeReviewService,
            AlternativeFinderService alternativeFinderService,
            GapRecommendationService gapRecommendationService,
            DailyQuotaService dailyQuotaService,
            UserListReads listReads
    ) {
        this.listReads = listReads;
        this.currentUserService = currentUserService;
        this.dailyQuotaService = dailyQuotaService;
        this.processingJobRepository = processingJobRepository;
        this.savedPlaceRepository = savedPlaceRepository;
        this.tripService = tripService;
        this.itineraryRepository = itineraryRepository;
        this.tripRepository = tripRepository;
        this.tripPlaceRepository = tripPlaceRepository;
        this.weatherRecoveryService = weatherRecoveryService;
        this.placeReviewService = placeReviewService;
        this.alternativeFinderService = alternativeFinderService;
        this.gapRecommendationService = gapRecommendationService;
    }

    // 앱(trova-app TRIP_TITLE_MAX_LENGTH)과 같은 제한. 서버가 막지 않으면 DB varchar(255)를 넘는 요청이
    // 500으로 터졌다(#23).
    static final int TRIP_TITLE_MAX_LENGTH = 50;
    // 여행은 하루마다 일정(Itinerary) 행을 만든다 — 상한이 없으면 3년짜리 여행 한 번에 1,096행이 생겼다(#25).
    static final int TRIP_MAX_DAYS = 30;

    private static boolean isValidTripTitle(String title) {
        return title != null && !title.isBlank() && title.trim().length() <= TRIP_TITLE_MAX_LENGTH;
    }

    public record ConfirmTripRequest(String title, LocalDate startDate) {
    }

    public record CreateTripRequest(String title, LocalDate startDate, LocalDate endDate) {
    }

    // fitRoute: 맨 끝 대신 동선에 맞는 자리에 시간을 매겨 넣는다(#221, 일정 초안에서 뺀 장소 찾아 넣기).
    /** allowOtherDay: 같은 여행의 다른 날에 이미 있다는 409를 받은 뒤 사용자가 그래도 담겠다고 했을 때(#233). */
    public record AddPlaceRequest(String googlePlaceId, Boolean fitRoute, Boolean allowOtherDay) {
    }

    public record ReplaceRequest(String googlePlaceId) {
    }

    public record InsertRequest(Long afterTripPlaceId, String googlePlaceId) {
    }

    public record ReorderRequest(String direction) {
    }

    /** booked: 예약 표시(true 표시, false 풀기). 예전 앱은 보내지 않으므로 null이면 그대로 둔다. */
    public record UpdateDetailsRequest(
            LocalTime visitStartTime, LocalTime visitEndTime, String arrivalTransportMode, String memo, Boolean booked
    ) {
        public UpdateDetailsRequest(
                LocalTime visitStartTime, LocalTime visitEndTime, String arrivalTransportMode, String memo
        ) {
            this(visitStartTime, visitEndTime, arrivalTransportMode, memo, null);
        }
    }

    public record TripResponse(Long id, String title, LocalDate startDate, LocalDate endDate,
                               int placeCount, List<String> regions, String role, int memberCount, List<TripMembershipService.Member> members) {
        static TripResponse from(Trip trip) {
            return from(trip, List.of(), trip.getUser().getId());
        }

        static TripResponse from(Trip trip, List<String> placeRegions, Long viewerId) {
            // 많이 나온 지역 순, 같으면 먼저 나온 지역(일차·방문 순서) — 최대 2개("제주", "김해·부산").
            Map<String, Long> counts = placeRegions.stream()
                    .filter(r -> r != null && !r.isBlank())
                    .collect(Collectors.groupingBy(r -> r, LinkedHashMap::new,
                            Collectors.counting()));
            List<String> regions = counts.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .limit(2)
                    .map(Map.Entry::getKey)
                    .toList();
            return new TripResponse(trip.getId(), trip.getTitle(), trip.getStartDate(), trip.getEndDate(),
                    placeRegions.size(), regions, trip.getUser().getId().equals(viewerId) ? "OWNER" : "EDITOR",
                    trip.getMembers().size(), TripMembershipService.members(trip).stream().limit(4).toList());
        }
    }

    public record TripPlaceResponse(
            Long id, String placeName, String region, String category,
            Double latitude, Double longitude, String phone, String address,
            int visitOrder, String source, String googlePlaceId,
            LocalTime visitStartTime, LocalTime visitEndTime, String arrivalTransportMode, String memo, long version,
            // 국내면 true, 해외면 false, 주소·좌표가 없어 모르면 null(예약 연결 업체 고르기).
            Boolean domestic,
            // 예약 표시. 없으면 셋 다 null. bookedByName은 체크한 사람의 표시 이름이고, 여행 장소를 돌려주는 모든 응답에 채운다(탈퇴했으면 null).
            LocalDateTime bookedAt, Long bookedByUserId, String bookedByName
    ) {
        static TripPlaceResponse from(TripPlace p) {
            return from(p, null);
        }

        static TripPlaceResponse from(TripPlace p, String bookedByName) {
            return new TripPlaceResponse(
                    p.getId(), p.getPlaceName(), p.getRegion(), p.getCategory(),
                    p.getLatitude(), p.getLongitude(), p.getPhone(), p.getAddress(),
                    p.getVisitOrder(), p.getSource().name(), p.getGooglePlaceId(),
                    p.getVisitStartTime(), p.getVisitEndTime(),
                    p.getArrivalTransportMode() != null ? p.getArrivalTransportMode().name() : null,
                    p.getMemo(), p.getVersion(),
                    KoreaRegion.domesticOrNull(p.getAddress(), p.getLatitude(), p.getLongitude()),
                    p.getBookedAt(), p.getBookedByUserId(), p.getBookedAt() == null ? null : bookedByName);
        }

        static TripPlaceResponse from(TripDetailRow r) {
            return new TripPlaceResponse(
                    r.placeId(), r.placeName(), r.region(), r.category(),
                    r.latitude(), r.longitude(), r.phone(), r.address(),
                    r.visitOrder(), r.source().name(), r.googlePlaceId(),
                    r.visitStartTime(), r.visitEndTime(),
                    r.arrivalTransportMode() != null ? r.arrivalTransportMode().name() : null,
                    r.memo(), r.version(),
                    KoreaRegion.domesticOrNull(r.address(), r.latitude(), r.longitude()),
                    r.bookedAt(), r.bookedByUserId(), r.bookedByName());
        }
    }

    public record AlternativeCandidateResponse(
            Long placeId, String googlePlaceId, String name, String category,
            Double rating, Integer userRatingCount, Double latitude, Double longitude, String address,
            Double distanceToNextKm, Integer estimatedTravelMinutes,
            Boolean isCongestionAvailable, String congestionLevel, String recommendationReason
    ) {
        static AlternativeCandidateResponse from(AlternativeCandidate c) {
            return from(c, c.recommendationReason());
        }

        static AlternativeCandidateResponse from(AlternativeCandidate c, String recommendationReason) {
            return new AlternativeCandidateResponse(
                    c.placeId(), c.googlePlaceId(), c.name(), c.category(), c.rating(), c.userRatingCount(),
                    c.latitude(), c.longitude(), c.address(), c.distanceToNextKm(), c.estimatedTravelMinutes(),
                    c.isCongestionAvailable(), c.congestionLevel(), recommendationReason);
        }
    }

    public record GapResponse(
            Long beforePlaceId, Long afterPlaceId, int gapMinutes, List<AlternativeCandidateResponse> recommendations
    ) {
        static GapResponse from(GapRecommendationService.Gap gap) {
            return new GapResponse(
                    gap.beforePlaceId(), gap.afterPlaceId(), gap.gapMinutes(),
                    gap.recommendations().stream().map(AlternativeCandidateResponse::from).toList());
        }
    }

    public record ItineraryResponse(Long id, int day, LocalDate date, List<TripPlaceResponse> places) {
    }

    public record TripDetailResponse(
            Long id, String title, LocalDate startDate, LocalDate endDate, List<ItineraryResponse> days, long version
    ) {
    }

    public record WeatherCheckResponse(boolean notified, String message) {
    }

    public record TripPlaceDetailResponse(
            Long id, String googlePlaceId, String name, String category,
            Double rating, Integer userRatingCount, String priceLevel,
            Double latitude, Double longitude, String address,
            String highlights, List<String> pros, List<String> cons,
            String hours, String fee, List<String> tips, List<String> checklist,
            List<String> reviewSnippets, String phone
    ) {
        static TripPlaceDetailResponse from(Place place, PlaceReviewService.PlaceReviewInfo reviewInfo) {
            ReviewSummary summary = reviewInfo.summary();
            return new TripPlaceDetailResponse(
                    place.getId(), place.getGooglePlaceId(), place.getName(), place.getCategory(),
                    place.getRating(), place.getUserRatingCount(), place.getPriceLevel(),
                    place.getLatitude(), place.getLongitude(), place.getAddress(),
                    summary.highlights(), summary.pros(), summary.cons(),
                    summary.hours(), summary.fee(), summary.tips(), summary.checklist(),
                    reviewInfo.snippets(), reviewInfo.phone());
        }
    }

    @PostMapping("/api/trips")
    public ResponseEntity<TripResponse> createTrip(
            Authentication authentication, @RequestBody CreateTripRequest request
    ) {
        if (request == null || !isValidTripTitle(request.title())
                || request.startDate() == null || request.endDate() == null
                || request.endDate().isBefore(request.startDate())
                || ChronoUnit.DAYS.between(request.startDate(), request.endDate()) + 1 > TRIP_MAX_DAYS) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        Trip trip = tripService.createTrip(user, request.title(), request.startDate(), request.endDate());
        return ResponseEntity.ok(TripResponse.from(trip));
    }

    @GetMapping("/api/trips")
    public List<TripResponse> listTrips(Authentication authentication) {
        Long userId = currentUserService.resolveUserId(authentication);
        // 이름이 같은 여행을 목록에서 구분할 수 없었다(#123) — 장소 수와 가장 많이 나온 지역(최대 2개)을 함께 준다.
        return listReads.trips(userId, () -> tripService.listTripSummaries(userId).stream()
                .map(s -> TripResponse.from(s.trip(), s.regions(), userId)).toList());
    }

    @GetMapping("/api/trips/{id}")
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public ResponseEntity<TripDetailResponse> getTrip(
            Authentication authentication, @PathVariable Long id
    ) {
        // 예열 뒤 SQL 2회(#476): 사용자 확인은 메모리(ADR 0036), 머리+소유자 1회, 일차 left join 장소 1회.
        // 조회 행이 없으면 비멤버(403)와 삭제된 여행(404)을 구분한다.
        // SUPPORTS: 트랜잭션 없이 두 조회가 연결 하나를 같이 쓴다(ADR 0076).
        Long userId = currentUserService.resolveUserId(authentication);
        return tripRepository.findDetailHeader(id, userId)
                .map(header -> ResponseEntity.ok(toDetail(header, tripRepository.findDetailRows(header.id()))))
                .orElseGet(() -> {
                    if (tripRepository.existsById(id)) throw new TripAccess.Denied(TripAccess.MEMBER_REQUIRED);
                    return ResponseEntity.notFound().build();
                });
    }

    /** 일차·방문 순서로 정렬된 줄을 한 번 훑어 일차별로 묶는다. 장소 칸이 빈 줄은 빈 일차다. */
    static TripDetailResponse toDetail(TripDetailHeader header, List<TripDetailRow> rows) {
        List<ItineraryResponse> days = new ArrayList<>();
        int i = 0;
        while (i < rows.size()) {
            TripDetailRow first = rows.get(i);
            List<TripPlaceResponse> places = new ArrayList<>();
            while (i < rows.size() && rows.get(i).itineraryId().equals(first.itineraryId())) {
                TripDetailRow row = rows.get(i);
                if (row.placeId() != null) {
                    places.add(TripPlaceResponse.from(row));
                }
                i++;
            }
            days.add(new ItineraryResponse(first.itineraryId(), first.day(), first.date(), places));
        }
        return new TripDetailResponse(header.id(), header.title(), header.startDate(), header.endDate(), days, header.version());
    }

    public record SetTripDatesRequest(LocalDate startDate) {
    }

    /** 여행 날짜 정하기·바꾸기(#181) — 시작일만 받고 종료일·일차 날짜는 서버가 계산한다. 응답은 여행 상세와 같다. */
    @PatchMapping("/api/trips/{id}/dates")
    public ResponseEntity<TripDetailResponse> setTripDates(
            Authentication authentication, @PathVariable Long id, @RequestBody SetTripDatesRequest request
    ) {
        if (request == null || request.startDate() == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.setDates(user, id, request.startDate())
                .map(trip -> ResponseEntity.ok(toDetail(trip)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record RenameTripRequest(String title) {
    }

    /** 여행 이름 바꾸기(#221). 응답은 여행 상세와 같다. */
    @PatchMapping("/api/trips/{id}/title")
    public ResponseEntity<TripDetailResponse> renameTrip(
            Authentication authentication, @PathVariable Long id, @RequestBody RenameTripRequest request
    ) {
        if (request == null || !isValidTripTitle(request.title())) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.rename(user, id, request.title())
                .map(trip -> ResponseEntity.ok(toDetail(trip)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    private TripDetailResponse toDetail(Trip trip) {
        List<TripPlace> allPlaces = tripPlaceRepository.findByTripOrderByDayAndVisitOrder(trip);
        Map<Long, String> bookerNames = bookerNames(allPlaces);
        Map<Long, List<TripPlace>> placesByDay = allPlaces.stream()
                .collect(Collectors.groupingBy(place -> place.getItinerary().getId()));
        List<ItineraryResponse> days = itineraryRepository.findByTripOrderByDay(trip).stream()
                .map(itinerary -> new ItineraryResponse(
                        itinerary.getId(), itinerary.getDay(), itinerary.getDate(),
                        placesByDay.getOrDefault(itinerary.getId(), List.of()).stream()
                                .map(place -> TripPlaceResponse.from(place, bookerNames.get(place.getBookedByUserId())))
                                .toList()))
                .toList();
        return new TripDetailResponse(trip.getId(), trip.getTitle(), trip.getStartDate(), trip.getEndDate(), days, trip.getVersion());
    }

    /** 장소 하나의 응답. 예약 표시가 있을 때만 체크한 사람 이름 한 칸을 더 읽는다(없으면 쿼리 없음). */
    private TripPlaceResponse placeResponse(TripPlace place) {
        Long bookerId = place.getBookedByUserId();
        String name = bookerId == null ? null : tripPlaceRepository.findUserNickname(bookerId).orElse(null);
        return TripPlaceResponse.from(place, name);
    }

    /** 장소 여러 개의 응답. 예약 표시가 하나라도 있으면 이름을 한 번에 읽는다(쿼리 최대 하나). */
    private List<TripPlaceResponse> placeResponses(List<TripPlace> places) {
        Map<Long, String> names = bookerNames(places);
        return places.stream()
                .map(place -> TripPlaceResponse.from(place, names.get(place.getBookedByUserId())))
                .toList();
    }

    private Map<Long, String> bookerNames(List<TripPlace> places) {
        Set<Long> ids = places.stream()
                .map(TripPlace::getBookedByUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> names = new HashMap<>();
        if (!ids.isEmpty()) {
            tripPlaceRepository.findUserNicknames(ids).forEach(u -> names.put(u.id(), u.nickname()));
        }
        return names;
    }

    @DeleteMapping("/api/trips/{id}")
    public ResponseEntity<Void> deleteTrip(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        boolean deleted = tripService.deleteTrip(user, id);
        return deleted ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @PostMapping("/api/trips/{tripId}/days/{day}/places")
    public ResponseEntity<TripPlaceResponse> addPlace(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day,
            @RequestBody AddPlaceRequest request
    ) {
        if (request == null || request.googlePlaceId() == null || request.googlePlaceId().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.addPlaceToDay(user, tripId, day, request.googlePlaceId(),
                        Boolean.TRUE.equals(request.fitRoute()), Boolean.TRUE.equals(request.allowOtherDay()))
                .map(place -> ResponseEntity.ok(placeResponse(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record AddVideoPlaceRequest(Long savedPlaceId, Boolean allowOtherDay) {
    }

    /**
     * 영상에서 찾은 장소 하나를 이 여행의 그 일차 끝에 담는다(#126). 영상 장소·여행이 본인 것이 아니면 404.
     * 이미 이 여행에 있으면 409(DuplicateTripPlaceHandler, #233).
     */
    @PostMapping("/api/trips/{tripId}/days/{day}/video-places")
    public ResponseEntity<TripPlaceResponse> addVideoPlace(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day,
            @RequestBody AddVideoPlaceRequest request
    ) {
        if (request == null || request.savedPlaceId() == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.addVideoPlaceToDay(user, tripId, day, request.savedPlaceId(), Boolean.TRUE.equals(request.allowOtherDay()))
                .map(place -> ResponseEntity.ok(placeResponse(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/api/trip-places/{id}/replace")
    public ResponseEntity<TripPlaceResponse> replacePlace(
            Authentication authentication, @PathVariable Long id, @RequestBody ReplaceRequest request
    ) {
        if (request == null || request.googlePlaceId() == null || request.googlePlaceId().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.replacePlace(user, id, request.googlePlaceId())
                .map(place -> ResponseEntity.ok(placeResponse(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/api/trip-places/insert")
    public ResponseEntity<TripPlaceResponse> insertPlace(
            Authentication authentication, @RequestBody InsertRequest request
    ) {
        if (request == null || request.afterTripPlaceId() == null
                || request.googlePlaceId() == null || request.googlePlaceId().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.insertPlaceAfter(user, request.afterTripPlaceId(), request.googlePlaceId())
                .map(place -> ResponseEntity.ok(placeResponse(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/api/trip-places/{id}")
    public ResponseEntity<Void> removePlace(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        boolean removed = tripService.removePlace(user, id);
        return removed ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @PatchMapping("/api/trip-places/{id}/order")
    public ResponseEntity<TripPlaceResponse> reorderPlace(
            Authentication authentication, @PathVariable Long id, @RequestBody ReorderRequest request
    ) {
        if (request == null || request.direction() == null || !VALID_DIRECTIONS.contains(request.direction())) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return tripService.reorderPlace(user, id, request.direction())
                .map(place -> ResponseEntity.ok(placeResponse(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PatchMapping("/api/trip-places/{id}/details")
    public ResponseEntity<TripPlaceResponse> updateDetails(
            Authentication authentication, @PathVariable Long id, @RequestBody UpdateDetailsRequest request
    ) {
        if (request == null) {
            return ResponseEntity.badRequest().build();
        }
        TransportMode transportMode = null;
        if (request.arrivalTransportMode() != null) {
            try {
                transportMode = TransportMode.valueOf(request.arrivalTransportMode());
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }
        User user = currentUserService.resolve(authentication);
        return tripService.updateDetails(user, id, request.visitStartTime(), request.visitEndTime(), transportMode,
                        request.memo(), request.booked())
                .map(result -> ResponseEntity.ok(TripPlaceResponse.from(result.place(), result.bookedByName())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/trip-places/{id}/details")
    public ResponseEntity<TripPlaceDetailResponse> tripPlaceDetails(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        dailyQuotaService.consumePlaceCall(user);
        return tripService.resolveDetailsPlace(user, id)
                .flatMap(place -> placeReviewService.getOrGenerateSummary(place.getId())
                        .map(reviewInfo -> TripPlaceDetailResponse.from(place, reviewInfo)))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 영상 장소(SavedPlace)의 리뷰 요약(#235) — 일정 초안 장소는 아직 여행 장소가 아니라 위 API를 못 쓴다.
     * 구글 ID가 있으면 재사용하고, 없으면 지역을 붙여 검색해 3km 안의 후보로 연결하고 요약은 캐시를 쓴다.
     * 본인 장소가 아니거나 지도에서 못 찾으면 404.
     */
    @GetMapping("/api/saved-places/{id}/details")
    public ResponseEntity<TripPlaceDetailResponse> savedPlaceDetails(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        dailyQuotaService.consumePlaceCall(user);
        return tripService.resolveSavedPlaceForDetails(user, id)
                .flatMap(TripService.SavedPlaceMatch::place)
                .flatMap(place -> placeReviewService.getOrGenerateSummary(place.getId())
                        .map(reviewInfo -> TripPlaceDetailResponse.from(place, reviewInfo)))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 이 영상으로 이미 만든 여행. 소유한 영상에 아직 여행이 없으면 JSON null, 없는 영상·타인은 404. */
    @GetMapping("/api/places/videos/{jobId}/trip")
    public ResponseEntity<?> getVideoTrip(Authentication authentication, @PathVariable Long jobId) {
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findById(jobId)
                .filter(job -> job.getUser().getId().equals(user.getId()))
                .<ResponseEntity<?>>map(job -> tripService.findExistingTripForVideo(user, job)
                        .<ResponseEntity<?>>map(trip -> ResponseEntity.ok(TripResponse.from(trip)))
                        // 빈 본문은 출시 앱의 res.json()에서 파싱 오류가 된다.
                        .orElseGet(() -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body("null")))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/api/places/videos/{jobId}/confirm-trip")
    public ResponseEntity<TripResponse> confirmTrip(
            Authentication authentication, @PathVariable Long jobId, @RequestBody ConfirmTripRequest request
    ) {
        if (request == null || !isValidTripTitle(request.title())) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findById(jobId)
                .filter(job -> job.getUser().getId().equals(user.getId()))
                .map(job -> {
                    List<SavedPlace> places = savedPlaceRepository.findByProcessingJob(job);
                    // 같은 영상을 다시 추출한 작업이어도 이미 만든 여행이 있으면 새로 만들지 않는다(#19).
                    Trip trip = tripService.findExistingTripForVideo(user, job)
                            .orElseGet(() -> tripService.confirmVideoPlacesIntoTrip(
                                    user, request.title(), places, request.startDate()));
                    return ResponseEntity.ok(TripResponse.from(trip));
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/api/trips/{tripId}/days/{day}/optimize-route")
    public ResponseEntity<List<TripPlaceResponse>> optimizeRoute(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day
    ) {
        User user = currentUserService.resolve(authentication);
        return tripService.optimizeRoute(user, tripId, day)
                .map(places -> ResponseEntity.ok(placeResponses(places)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record RestoreDayRequest(List<TripService.ScheduleEntry> places) {
    }

    // 동선 다듬기 되돌리기(#414). 그날 장소 목록이 달라졌으면 409.
    @PostMapping("/api/trips/{tripId}/days/{day}/restore")
    public ResponseEntity<List<TripPlaceResponse>> restoreDay(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day,
            @RequestBody RestoreDayRequest body
    ) {
        User user = currentUserService.resolve(authentication);
        Optional<Trip> trip = tripRepository.findById(tripId).filter(t -> TripAccess.requireMember(t, user));
        // 없는 일차는 다른 일차 API처럼 404다. 409는 그날 장소 목록이 달라졌을 때만 쓴다.
        if (trip.isEmpty() || itineraryRepository.findByTripAndDay(trip.get(), day).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return tripService.restoreDay(user, tripId, day, body == null ? null : body.places())
                .map(places -> ResponseEntity.ok(placeResponses(places)))
                .orElseGet(() -> ResponseEntity.status(409).build());
    }

    @PostMapping("/api/trips/{tripId}/days/{day}/weather-check")
    public ResponseEntity<WeatherCheckResponse> weatherCheck(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day
    ) {
        User user = currentUserService.resolve(authentication);
        return tripRepository.findById(tripId)
                .filter(trip -> TripAccess.requireMember(trip, user))
                .flatMap(trip -> itineraryRepository.findByTripAndDay(trip, day))
                .map(itinerary -> {
                    // 이유 하나만 사람이 읽는 문장으로(#202) — 예전엔 "알림을 만들 조건이 아니에요(비 소식 없음/…)".
                    WeatherRecoveryService.Check check = weatherRecoveryService.check(itinerary);
                    return ResponseEntity.ok(new WeatherCheckResponse(check.notification() != null, check.message()));
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/trip-places/{id}/alternatives")
    public ResponseEntity<List<AlternativeCandidateResponse>> findAlternatives(
            Authentication authentication, @PathVariable Long id,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Boolean indoor,
            @RequestParam(required = false) Double maxDistanceKm,
            @RequestParam(required = false) Integer maxTravelMinutes,
            @RequestParam(required = false) String transportMode
    ) {
        // 사용자 ID만 쓰므로 예열 뒤에는 사용자 행을 읽지 않는다(ADR 0036, T84) — 예전에는 트랜잭션 조회라 COMMIT 왕복까지 들었다.
        Long userId = currentUserService.resolveUserId(authentication);
        dailyQuotaService.consumePlaceCall(userId);
        TransportMode mode = null;
        if (transportMode != null) {
            try {
                mode = TransportMode.valueOf(transportMode);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().build();
            }
        }
        AlternativeFilter filter = new AlternativeFilter(
                category, indoor, maxDistanceKm, maxTravelMinutes, mode);
        return alternativeFinderService.findAlternativesForUserId(userId, id, filter)
                .map(candidates -> ResponseEntity.ok(candidates.stream().map(AlternativeCandidateResponse::from).toList()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/trips/{tripId}/days/{day}/gap-recommendations")
    public ResponseEntity<List<GapResponse>> gapRecommendations(
            Authentication authentication, @PathVariable Long tripId, @PathVariable int day
    ) {
        // 사용자 ID만 쓰므로 예열 뒤에는 사용자 행을 읽지 않는다(ADR 0036, #482).
        Long userId = currentUserService.resolveUserId(authentication);
        return gapRecommendationService.findGaps(userId, tripId, day)
                .map(gaps -> ResponseEntity.ok(gaps.stream().map(GapResponse::from).toList()))
                .orElseGet(() -> {
                    tripRepository.findById(tripId).ifPresent(trip -> TripAccess.requireMember(trip, currentUserService.resolve(authentication)));
                    return ResponseEntity.notFound().build();
                });
    }
}

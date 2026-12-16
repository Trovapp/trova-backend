package com.trova.backend.recommendation;

import com.trova.backend.entity.Place;
import com.trova.backend.entity.User;
import com.trova.backend.repository.CandidateFactsJdbcRepository;
import com.trova.backend.repository.GapPlaceRow;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 시간이 입력된 연속 장소 사이에 30분 넘는 공백이 있으면, 두 장소의 중간지점
 * 기준으로 갈 만한 곳을 추천한다. 시간이 하나라도 비어있는 쌍은 건너뛴다 —
 * 임의로 시간을 추정하지 않는다.
 */
@Service
public class GapRecommendationService {

    private static final Logger log = LoggerFactory.getLogger(GapRecommendationService.class);

    private static final Duration GAP_THRESHOLD = Duration.ofMinutes(30);
    static final LocalTime DAY_END = LocalTime.of(21, 0);
    private static final LocalTime LUNCH_FROM = LocalTime.of(11, 0);
    private static final LocalTime LUNCH_TO = LocalTime.of(14, 0);
    private static final LocalTime DINNER_FROM = LocalTime.of(17, 0);
    private static final LocalTime DINNER_TO = LocalTime.of(20, 0);
    private static final double SEARCH_RADIUS_METERS = 1500;
    // AlternativeFinderService와 동일한 이유로 곱셈 부스트 + 바닥값을 쓴다
    // (2026-09-14 실측 — 덧셈 부스트는 인기 랜드마크 baseScore 앞에서 무의미했음).
    private static final double PERSONALIZATION_BOOST_WEIGHT = 0.6;
    private static final double MIN_BASE_SCORE_FOR_BOOST = 1.0;

    public record Gap(Long beforePlaceId, Long afterPlaceId, int gapMinutes, List<AlternativeCandidate> recommendations) {
    }

    private final SavedPlaceRepository savedPlaceRepository;
    private final TripPlaceRepository tripPlaceRepository;
    private final PlaceCatalogService placeCatalogService;
    private final ApiCallLogService apiCallLogService;
    private final PlaceEmbeddingService placeEmbeddingService;
    private final PersonalizationService personalizationService;
    private final DailyQuotaService dailyQuotaService;
    private final CandidateFactsJdbcRepository candidateFactsJdbcRepository;
    private final GapNearbySearch nearbySearch;

    /** 묶기·동시 검색 없이 예전처럼 차례로 검색한다(테스트·대화 도구 테스트용). */
    public GapRecommendationService(
            SavedPlaceRepository savedPlaceRepository, TripPlaceRepository tripPlaceRepository,
            GooglePlacesApiClient googlePlacesApiClient, PlaceCatalogService placeCatalogService, ApiCallLogService apiCallLogService,
            PlaceEmbeddingService placeEmbeddingService, PersonalizationService personalizationService,
            DailyQuotaService dailyQuotaService, CandidateFactsJdbcRepository candidateFactsJdbcRepository
    ) {
        this(savedPlaceRepository, tripPlaceRepository, googlePlacesApiClient, placeCatalogService, apiCallLogService,
                placeEmbeddingService, personalizationService, dailyQuotaService, candidateFactsJdbcRepository, null);
    }

    @Autowired
    public GapRecommendationService(
            SavedPlaceRepository savedPlaceRepository, TripPlaceRepository tripPlaceRepository,
            GooglePlacesApiClient googlePlacesApiClient, PlaceCatalogService placeCatalogService, ApiCallLogService apiCallLogService,
            PlaceEmbeddingService placeEmbeddingService, PersonalizationService personalizationService,
            DailyQuotaService dailyQuotaService, CandidateFactsJdbcRepository candidateFactsJdbcRepository,
            GapNearbySearch nearbySearch
    ) {
        // null이면(위 생성자, Mockito @InjectMocks) 예전처럼 차례로 검색한다.
        this.nearbySearch = nearbySearch != null ? nearbySearch : GapNearbySearch.sequential(googlePlacesApiClient);
        this.candidateFactsJdbcRepository = candidateFactsJdbcRepository;
        this.savedPlaceRepository = savedPlaceRepository;
        this.tripPlaceRepository = tripPlaceRepository;
        this.placeCatalogService = placeCatalogService;
        this.apiCallLogService = apiCallLogService;
        this.placeEmbeddingService = placeEmbeddingService;
        this.personalizationService = personalizationService;
        this.dailyQuotaService = dailyQuotaService;
    }

    public Optional<List<Gap>> findGaps(User user, Long tripId, int day) {
        return findGaps(user.getId(), tripId, day);
    }

    /**
     * 남의 여행·없는 여행·없는 일차는 빈 값. 일차와 장소는 소유자 조건을 건 조회 한 번으로 읽는다(#482) — 예전에는
     * 여행·일차·장소 엔티티와 기본 EAGER 연관(일차의 여행, 장소의 일차)을 따로 읽어 SQL이 5~6번이었다.
     */
    public Optional<List<Gap>> findGaps(Long userId, Long tripId, int day) {
        return findGaps(userId, tripId, day, null);
    }

    /** 대화에서 선택한 빈 시간만 검색하고 차감한다. */
    public Optional<Gap> findGap(User user, Long tripId, int day, Long beforePlaceId) {
        return findGaps(user.getId(), tripId, day, beforePlaceId)
                .flatMap(gaps -> gaps.stream().findFirst());
    }

    private Optional<List<Gap>> findGaps(Long userId, Long tripId, int day, Long beforePlaceId) {
        List<GapPlaceRow> rows = tripPlaceRepository.findGapPlaceRows(tripId, userId, day);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        long itineraryCount = rows.stream().map(GapPlaceRow::itineraryId).distinct().count();
        if (itineraryCount > 1) {
            // 이전 findByTripAndDay(Optional)와 같이 같은 일차가 둘이면 결과 하나를 고르지 않고 실패한다.
            throw new IncorrectResultSizeDataAccessException(1, (int) itineraryCount);
        }
        List<GapPlaceRow> places = rows.stream().filter(row -> row.placeId() != null).toList();
        return Optional.of(computeGaps(places, userId, beforePlaceId));
    }

    /** 추천을 찾을 빈 시간 하나(검색 위치·시간대·이웃 장소). */
    private record GapSpec(Long beforePlaceId, Long afterPlaceId, int gapMinutes, double lat, double lng,
                           LocalTime from, LocalTime to, List<GapPlaceRow> neighbors) {
    }

    private List<Gap> computeGaps(List<GapPlaceRow> places, Long userId, Long beforePlaceId) {
        List<GapSpec> specs = findGapSpecs(places, beforePlaceId);
        List<Gap> gaps = new ArrayList<>();
        if (!nearbySearch.parallel()) {
            for (GapSpec spec : specs) {
                // ADR 0057: Google 검색 직전에 한 번 차감한다. 한도 초과는 검색 실패 폴백 바깥에서 던져 429가 된다 —
                // 빈 시간이 둘이고 남은 한도가 하나면 첫 검색·처리만 하고 두 번째 직전에 끝난다.
                dailyQuotaService.consumePlaceCall(userId);
                gaps.add(toGap(userId, spec, startSearch(spec).future().join()));
            }
            return gaps;
        }
        // 동시 검색(ADR 0075): 빈 시간 순서대로 차감하고, 차감이 된 검색만 바로 보낸다. 차감과 검색이 1:1이고 차감이 늘 검색보다
        // 먼저라 0057의 의미(검색 직전 차감, 실패한 시도도 차감, 남은 한도 k개면 앞 k개만 검색하고 429, 부분 응답 없음)가 같다.
        // 기다림은 요청 하나에 wait-ms까지(T92 수정 1). 넘긴 검색은 빈 후보가 되고, 끝나면(정상·예외 모두) 아직 줄에 있는
        // 검색은 취소해 Google을 부르지 않는다. 그래서 응답을 포기한 요청의 검색이 줄에 쌓이지 않는다.
        List<GapNearbySearch.Search> started = new ArrayList<>();
        int consumed = 0;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(nearbySearch.waitMs());
        try {
            try {
                for (GapSpec spec : specs) {
                    dailyQuotaService.consumePlaceCall(userId);
                    started.add(startSearch(spec));
                }
            } catch (RuntimeException quotaFailure) {
                // 이미 보낸 검색은 기다림 상한까지 기다려 Google 호출 기록만 남긴다(예전에도 앞 검색의 기록은 남았다). 순위는 만들지 않는다.
                for (GapNearbySearch.Search search : started) {
                    consumed++;
                    recordOnly(await(search, deadline));
                }
                throw quotaFailure;
            }
            // 순위(DB)는 요청 스레드에서 빈 시간 순서대로. DB 연결을 한 요청이 여러 개 잡지 않게 한다.
            for (int i = 0; i < specs.size(); i++) {
                GapNearbySearch.Result outcome = await(started.get(i), deadline);
                consumed++;
                gaps.add(toGap(userId, specs.get(i), outcome));
            }
            return gaps;
        } finally {
            // 순위 중 예외 등으로 받지 않은 검색: 끝났으면 호출 기록만 남기고, 아니면 취소한다.
            for (int i = consumed; i < started.size(); i++) {
                abandon(started.get(i));
            }
        }
    }

    /**
     * 검색 결과를 기다림 상한까지 기다린다. 넘기면 검색을 취소하고 실패 결과(빈 후보)를 돌려준다. 취소로 Google을 부르지 않게 됐거나
     * 남의 검색에 합류했으면 호출 기록을 남기지 않는 결과(shared), 이미 부르는 중이면 이 요청이 실패 기록을 남기는 결과다.
     */
    private GapNearbySearch.Result await(GapNearbySearch.Search search, long deadlineNanos) {
        long remaining = Math.max(0, deadlineNanos - System.nanoTime());
        try {
            return search.future().get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            boolean notCalled = search.cancel();
            RuntimeException failure = new GapNearbySearch.NotSearchedException("검색 응답을 기다리는 시간이 지났습니다");
            return new GapNearbySearch.Result(null, failure, nearbySearch.waitMs(), notCalled || search.shared());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            RuntimeException failure = e.getCause() instanceof RuntimeException runtime ? runtime : new IllegalStateException(e.getCause());
            return new GapNearbySearch.Result(null, failure, 0, search.shared());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            boolean notCalled = search.cancel();
            return new GapNearbySearch.Result(null, new GapNearbySearch.NotSearchedException("검색을 기다리다 끊겼습니다"), 0,
                    notCalled || search.shared());
        }
    }

    /** 받지 않고 떠나는 검색. 끝났으면 호출 기록만, 아직이면 취소하고 이미 부르는 중이면 실패 기록을 남긴다. */
    private void abandon(GapNearbySearch.Search search) {
        try {
            if (search.future().isDone()) {
                recordOnly(search.future().getNow(null));
                return;
            }
            if (!search.cancel() && !search.shared()) {
                apiCallLogService.recordCall("google-places", "nearby-search-alternative", 0, false, "응답을 기다리지 않음");
            }
        } catch (RuntimeException e) {
            // 정리 중 실패가 원래 예외를 가리지 않게 한다.
            log.warn("빈 시간 검색 정리 실패", e);
        }
    }

    private Gap toGap(Long userId, GapSpec spec, GapNearbySearch.Result outcome) {
        return new Gap(spec.beforePlaceId(), spec.afterPlaceId(), spec.gapMinutes(), rank(userId, spec.neighbors(), outcome));
    }

    private GapNearbySearch.Search startSearch(GapSpec spec) {
        // 점심·저녁 시간대가 걸리면 식당부터 찾는다 — 점심 시간 빈칸에 호텔·역·대학교가 20개 넘게 섞여 나왔다(#414).
        String includedType = overlaps(spec.from(), spec.to(), LUNCH_FROM, LUNCH_TO)
                || overlaps(spec.from(), spec.to(), DINNER_FROM, DINNER_TO) ? "restaurant" : null;
        return nearbySearch.start(spec.lat(), spec.lng(), SEARCH_RADIUS_METERS, includedType);
    }

    /** 순위 없이 Google 호출 기록만. 남의 검색에 합류했으면 Google을 부르지 않았으므로 남기지 않는다. */
    private void recordOnly(GapNearbySearch.Result outcome) {
        if (outcome.shared()) {
            return;
        }
        if (outcome.failure() != null) {
            apiCallLogService.recordCall("google-places", "nearby-search-alternative", outcome.latencyMs(), false,
                    outcome.failure().getMessage());
        } else {
            apiCallLogService.recordCall("google-places", "nearby-search-alternative", outcome.latencyMs(), true, null);
        }
    }

    private List<GapSpec> findGapSpecs(List<GapPlaceRow> places, Long beforePlaceId) {
        List<GapSpec> gaps = new ArrayList<>();

        for (int i = 0; i < places.size() - 1; i++) {
            GapPlaceRow before = places.get(i);
            GapPlaceRow after = places.get(i + 1);
            if (beforePlaceId != null && !beforePlaceId.equals(before.placeId())) continue;
            LocalTime endTime = before.visitEndTime();
            LocalTime startTime = after.visitStartTime();
            if (endTime == null || startTime == null) {
                continue;
            }
            Duration gap = Duration.between(endTime, startTime);
            if (gap.compareTo(GAP_THRESHOLD) <= 0) {
                continue;
            }
            if (before.latitude() == null || before.longitude() == null
                    || after.latitude() == null || after.longitude() == null) {
                continue;
            }
            double midLat = (before.latitude() + after.latitude()) / 2;
            double midLng = (before.longitude() + after.longitude()) / 2;
            gaps.add(new GapSpec(before.placeId(), after.placeId(), (int) gap.toMinutes(),
                    midLat, midLng, endTime, startTime, List.of(before, after)));
        }

        // 마지막 장소 뒤 ~ 하루 끝(21:00)도 빈 시간이다 — 장소 사이만 봐서 09:00~10:00 한 곳뿐인 날에
        // "채울 빈 시간이 없어요"가 떴다(안드로이드 사용성 테스트 2026-11-12, #414). 마지막 장소 뒤에 넣으면 되므로
        // 기존 "뒤에 넣기"(insertPlaceAfter)를 그대로 쓴다.
        if (!places.isEmpty()) {
            GapPlaceRow last = places.get(places.size() - 1);
            LocalTime endTime = last.visitEndTime();
            if ((beforePlaceId == null || beforePlaceId.equals(last.placeId()))
                    && endTime != null && endTime.isBefore(DAY_END) && last.latitude() != null && last.longitude() != null) {
                Duration gap = Duration.between(endTime, DAY_END);
                if (gap.compareTo(GAP_THRESHOLD) > 0) {
                    gaps.add(new GapSpec(last.placeId(), null, (int) gap.toMinutes(),
                            last.latitude(), last.longitude(), endTime, DAY_END, List.of(last)));
                }
            }
        }
        return gaps;
    }

    private List<AlternativeCandidate> rank(Long userId, List<GapPlaceRow> neighbors, GapNearbySearch.Result outcome) {
        // 검색 실패를 500으로 흘려보내지 않는다 — AlternativeFinderService와 같은 원칙. 한도 초과는 computeGaps가 먼저 던진다.
        // 호출 기록 저장이 실패하면 이전처럼 실패 기록을 남기고 빈 후보로 둔다.
        // 남의 검색에 합류한 결과(shared)는 Google을 부르지 않았으므로 호출 기록을 남기지 않는다(ADR 0075).
        boolean logged = !outcome.shared();
        if (outcome.failure() != null) {
            if (logged) {
                apiCallLogService.recordCall("google-places", "nearby-search-alternative", outcome.latencyMs(), false,
                        outcome.failure().getMessage());
            }
            return rankCandidates(userId, neighbors, List.of(), List.of(), Optional.empty());
        }
        List<GooglePlacesNearbySearchResponse.Place> raw =
                outcome.response().places() != null ? outcome.response().places() : List.of();
        List<String> ids = raw.stream().map(GooglePlacesNearbySearchResponse.Place::id).distinct().toList();
        // 성공 기록은 바로 저장하지 않고 다음 SQL에 붙인다(T84) — 기록 INSERT·카탈로그 조회·카카오·임베딩 유무·개인화 줄을
        // 왕복 한 번으로. 묶음을 쓸 수 없거나(H2·바깥 트랜잭션·결과 없음) 실패하면 이전처럼 기록을 따로 저장하고,
        // 그 저장이 실패하면 이전처럼 실패 기록을 남기고 빈 후보로 둔다.
        CandidateFactsJdbcRepository.CallLogRow pendingLog = logged
                ? apiCallLogService.pendingSuccess("google-places", "nearby-search-alternative", outcome.latencyMs()) : null;
        CandidateFactsJdbcRepository.KnownCandidates known = raw.isEmpty() ? null : knownCandidates(userId, ids, pendingLog);
        if (logged && known != null) {
            apiCallLogService.pendingStored(pendingLog);
        } else if (logged) {
            try {
                apiCallLogService.storePending(pendingLog);
            } catch (Exception e) {
                apiCallLogService.recordCall("google-places", "nearby-search-alternative", outcome.latencyMs(), false, e.getMessage());
                return rankCandidates(userId, neighbors, List.of(), List.of(), Optional.empty());
            }
        }
        if (raw.isEmpty()) {
            return rankCandidates(userId, neighbors, raw, List.of(), Optional.empty());
        }
        // 모두 카탈로그에 있고 좌표 복구가 필요 없으면(이미 본 동네 — 대부분) 묶음 결과로 끝난다. 아니면 이전 경로(T82).
        Optional<List<Place>> knownOnly = known == null ? Optional.empty()
                : placeCatalogService.knownOnly(raw, known.placesByGoogleId());
        List<Place> candidates;
        Optional<CandidateFactsJdbcRepository.CandidateFacts> facts;
        if (knownOnly.isPresent()) {
            candidates = knownOnly.get();
            facts = Optional.of(known.facts());
        } else {
            candidates = placeCatalogService.upsertAll(raw);
            // 카카오 분류·임베딩 유무·개인화 줄을 한 번에 읽는다(T82). 실패하면(H2 등) 이전처럼 따로 읽는다.
            facts = candidateFacts(userId, candidates, ids);
        }
        return rankCandidates(userId, neighbors, raw, candidates, facts);
    }

    private List<AlternativeCandidate> rankCandidates(
            Long userId, List<GapPlaceRow> neighbors, List<GooglePlacesNearbySearchResponse.Place> raw,
            List<Place> candidates, Optional<CandidateFactsJdbcRepository.CandidateFacts> facts) {
        Map<String, List<String>> kakaoCategories = new HashMap<>();
        if (!raw.isEmpty()) {
            List<String> ids = raw.stream().map(GooglePlacesNearbySearchResponse.Place::id).distinct().toList();
            List<SavedPlaceRepository.KakaoCategoryRow> kakaoRows = facts.isPresent()
                    ? facts.get().kakaoCategories() : savedPlaceRepository.findKakaoCategories(userId, ids);
            for (SavedPlaceRepository.KakaoCategoryRow row : kakaoRows) {
                kakaoCategories.computeIfAbsent(row.googlePlaceId(), ignored -> new ArrayList<>()).add(row.category());
            }
        }
        // upsertAll은 검색 순서(중복 ID 포함)대로 카탈로그 행을 돌려준다.
        List<Place> filteredCandidates = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Place candidate = candidates.get(i);
            GooglePlacesNearbySearchResponse.Place source = raw.get(i);
            if (neighbors.stream().noneMatch(n -> isSameGooglePlace(candidate, n))
                    && GapStopPolicy.allows(source, candidate, kakaoCategories.getOrDefault(source.id(), List.of()))) {
                filteredCandidates.add(candidate);
            }
        }
        // Comparator 안에서 점수를 계산하면 정렬 비교마다(O(n log n)회) 매번 다시 계산된다 — 후보당 한 번만
        // 계산해 맵에 담아두고 정렬은 맵 조회만 한다. 개인화 점수는 후보마다 pgvector를 2번씩 조회하던 것을
        // 후보 전체에 대해 한 번으로 묶었다(#482, 운영 요청당 SQL 평균 20회의 대부분).
        Map<Long, Double> personalization;
        if (facts.isPresent()) {
            PlaceEmbeddingService.EmbeddingStats stats = placeEmbeddingService.ensureEmbeddingsWithWork(
                    filteredCandidates, facts.get().embeddedIds(), PlaceEmbeddingService.NO_WORK);
            // 새로 임베딩을 만든 후보가 있으면 이전처럼 저장 뒤에 개인화를 다시 읽는다. 없으면 이미 읽은 줄과 같다.
            personalization = stats.places() == 0
                    ? personalizationService.scoresFrom(facts.get().similarities(), filteredCandidates)
                    : personalizationService.personalizationScores(userId, filteredCandidates);
        } else {
            placeEmbeddingService.ensureEmbeddings(filteredCandidates);
            personalization = personalizationService.personalizationScores(userId, filteredCandidates);
        }
        Map<Long, Double> scoreByPlaceId = new HashMap<>();
        for (Place c : filteredCandidates) {
            double score = Math.max(PlaceScoring.baseScore(c), MIN_BASE_SCORE_FOR_BOOST)
                    * (1 + personalization.getOrDefault(c.getId(), 0.0) * PERSONALIZATION_BOOST_WEIGHT);
            scoreByPlaceId.put(c.getId(), score);
        }
        return filteredCandidates.stream()
                // 역순 comparingDouble은 NaN을 맨 앞에 둔다. 무효 점수는 별도로 뒤에 둔다(#487).
                .sorted(Comparator.comparingInt((Place c) -> Double.isFinite(scoreByPlaceId.get(c.getId())) ? 0 : 1)
                        .thenComparing(Comparator.comparingDouble((Place c) -> scoreByPlaceId.get(c.getId())).reversed()))
                .map(c -> new AlternativeCandidate(
                        c.getId(), c.getGooglePlaceId(), c.getName(), c.getCategory(), c.getRating(),
                        c.getUserRatingCount(), c.getLatitude(), c.getLongitude(), c.getAddress(),
                        null, null, false, null, null))
                .toList();
    }

    private CandidateFactsJdbcRepository.KnownCandidates knownCandidates(
            Long userId, List<String> googleIds, CandidateFactsJdbcRepository.CallLogRow pendingLog) {
        try {
            return candidateFactsJdbcRepository.findKnown(userId, googleIds, true, pendingLog);
        } catch (Exception e) {
            // 한 문장이라 붙인 기록 INSERT도 함께 취소됐다 — 호출자가 기록을 따로 저장하고 이전 경로로 간다.
            log.warn("후보 카탈로그·사실 묶음 조회 실패, 이전 경로로 읽습니다", e);
            return null;
        }
    }

    private Optional<CandidateFactsJdbcRepository.CandidateFacts> candidateFacts(
            Long userId, List<Place> candidates, List<String> googleIds) {
        List<Long> ids = candidates.stream().map(Place::getId).distinct().toList();
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(candidateFactsJdbcRepository.find(userId, ids, googleIds));
        } catch (Exception e) {
            log.warn("후보 사실 묶음 조회 실패, 따로 조회합니다", e);
            return Optional.empty();
        }
    }

    private static boolean overlaps(LocalTime from, LocalTime to, LocalTime windowFrom, LocalTime windowTo) {
        return from.isBefore(windowTo) && to.isAfter(windowFrom);
    }

    private boolean isSameGooglePlace(Place candidate, GapPlaceRow tripPlace) {
        return tripPlace.googlePlaceId() != null
                && tripPlace.googlePlaceId().equals(candidate.getGooglePlaceId());
    }
}

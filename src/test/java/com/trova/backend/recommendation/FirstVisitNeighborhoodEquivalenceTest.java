package com.trova.backend.recommendation;

import com.trova.backend.embedding.GeminiEmbeddingClient;
import com.trova.backend.embedding.GeminiTextClient;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SignalType;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.entity.UserPreferenceSignal;
import com.trova.backend.repository.CandidateFactsJdbcRepository;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserPreferenceSignalRepository;
import com.trova.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * T82: 처음 보는 동네(카탈로그에 없던 후보가 섞인 검색 결과)에서 묶음 경로가 이전 경로와 같은 응답을 내는지
 * 실제 PostgreSQL 17 + pgvector에서 확인한다. T84: 이전 경로는 카탈로그·사실 한 문장 조회(findKnown)도 null로 막고,
 * 처음 보는 동네에서는 한 문장 조회가 "카탈로그에 없는 후보 있음"으로 T82 경로에 넘기는지, 이미 본 동네에서는 한 문장으로
 * 끝나고(find·upsertAll 쓰기 없음) 응답·점수 비트가 이전 경로와 같은지를 함께 본다.
 * - 묶음 경로: CandidateFactsJdbcRepository가 값을 돌려주고, 새 후보의 임베딩을 이번 요청에서 만들었으므로(stats.places() > 0)
 *   저장 뒤 개인화를 다시 읽는 분기(GapRecommendationService.rank, AlternativeFinderService.findAlternatives).
 * - 이전 경로: 묶음 조회가 null을 돌려주게 해서 main과 같이 카카오·임베딩 확인·개인화를 따로 조회한다.
 * 두 경로 모두 새 후보가 카탈로그에 없는 상태에서 시작한다(PlaceCatalogService가 트랜잭션 밖 조회 → 쓰기 트랜잭션에서
 * 새 후보만 넣고 기존 후보는 처음 읽은 행을 그대로 쓰는 prefetched 경로). 첫 실행 뒤 새 후보 행을 지우고 다시 실행한다.
 * 임베딩 목은 장소 이름마다 같은 벡터를 돌려주므로 두 실행의 새 후보 벡터가 같다. Docker가 없으면 건너뛴다.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=create",
        "app.quota.place-calls-per-day=100000000"})
// 컨테이너는 이 클래스가 끝나면 내려가므로 컨텍스트도 바로 닫는다(PersonalizationPgvectorEquivalenceTest와 같은 이유).
@DirtiesContext
class FirstVisitNeighborhoodEquivalenceTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.1-pg17").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final int DIMENSIONS = 768;
    private static final int EXISTING = 5;
    private static final int NEW = 5;

    @MockitoBean private GooglePlacesApiClient googlePlacesApiClient;
    @MockitoBean private GeminiEmbeddingClient geminiEmbeddingClient;
    @MockitoBean private GeminiTextClient geminiTextClient;
    @MockitoSpyBean private CandidateFactsJdbcRepository candidateFactsJdbcRepository;
    @MockitoSpyBean private PersonalizationService personalizationService;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private PlaceRepository places;
    @Autowired private UserPreferenceSignalRepository signals;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private SavedPlaceRepository savedPlaces;
    @Autowired private ProcessingJobRepository jobs;
    @Autowired private GapRecommendationService gapRecommendationService;
    @Autowired private AlternativeFinderService alternativeFinderService;

    private final Random random = new Random(8282);
    /** 임베딩 목: 텍스트 첫 단어(장소 이름)마다 정해 둔 벡터. */
    private final Map<String, float[]> vectorsByName = new HashMap<>();

    /** true면 묶음 조회(find·findKnown)가 null을 돌려준다 — 호출자는 T82 전 main처럼 따로 조회한다. */
    private volatile boolean legacy;
    /** 묶음 조회(find)마다 값을 돌려줬는지. */
    private final List<Boolean> factsReturned = Collections.synchronizedList(new ArrayList<>());
    /** 카탈로그·사실 묶음 조회(findKnown, T84)마다: null·partial(카탈로그에 없는 후보 있음)·complete. */
    private final List<String> knownCalls = Collections.synchronizedList(new ArrayList<>());
    /** 개인화 점수 계산마다 "메서드 → googlePlaceId:점수 비트". */
    private final List<String> scoreCalls = Collections.synchronizedList(new ArrayList<>());
    /** 임베딩 생성 요청마다 보낸 문장 수. */
    private final List<Integer> embedBatches = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768)");
        when(geminiEmbeddingClient.embedBatch(any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            embedBatches.add(texts.size());
            return Optional.of(texts.stream().map(text -> {
                float[] v = vectorsByName.get(text.split(" ")[0]);
                assertThat(v).as("임베딩 목에 없는 장소: %s", text).isNotNull();
                return v;
            }).toList());
        });
        when(geminiTextClient.generate(any())).thenReturn(Optional.empty());
        doAnswer(inv -> {
            Object facts = legacy ? null : inv.callRealMethod();
            factsReturned.add(facts != null);
            return facts;
        }).when(candidateFactsJdbcRepository).find(any(), anyList(), anyList());
        doAnswer(inv -> {
            CandidateFactsJdbcRepository.KnownCandidates known =
                    legacy ? null : (CandidateFactsJdbcRepository.KnownCandidates) inv.callRealMethod();
            List<String> googleIds = inv.getArgument(1);
            knownCalls.add(known == null ? "null"
                    : known.placesByGoogleId().keySet().containsAll(googleIds) ? "complete" : "partial");
            return known;
        }).when(candidateFactsJdbcRepository).findKnown(any(), anyList(), anyBoolean(), any());
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Map<Long, Double> scores = (Map<Long, Double>) inv.callRealMethod();
            scoreCalls.add("personalizationScores " + byGoogleId(inv.getArgument(1), scores));
            return scores;
        }).when(personalizationService).personalizationScores(any(), anyList());
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Map<Long, Double> scores = (Map<Long, Double>) inv.callRealMethod();
            scoreCalls.add("scoresFrom " + byGoogleId(inv.getArgument(1), scores));
            return scores;
        }).when(personalizationService).scoresFrom(anyList(), anyList());
    }

    private static String byGoogleId(List<Place> candidates, Map<Long, Double> scores) {
        return candidates.stream()
                .map(p -> p.getGooglePlaceId() + ":" + (scores.containsKey(p.getId())
                        ? Long.toHexString(Double.doubleToRawLongBits(scores.get(p.getId()))) : "-"))
                .collect(Collectors.joining(","));
    }

    // ---- 벡터·픽스처 ----

    private float[] randomUnit() {
        float[] v = new float[DIMENSIONS];
        double norm = 0;
        for (int i = 0; i < DIMENSIONS; i++) {
            v[i] = (float) random.nextGaussian();
            norm += v[i] * v[i];
        }
        for (int i = 0; i < DIMENSIONS; i++) {
            v[i] = (float) (v[i] / Math.sqrt(norm));
        }
        return v;
    }

    private static float[] mix(float[] a, float[] b) {
        float[] out = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = (a[i] + b[i]) / 2;
        }
        return out;
    }

    private static String literal(float[] v) {
        return "[" + IntStream.range(0, v.length).mapToObj(i -> String.valueOf(v[i])).collect(Collectors.joining(",")) + "]";
    }

    private Place stored(String name, float[] embedding) {
        Place place = places.save(new Place("fv-" + name, name, "restaurant", 4.0, 100, null, 37.5, 127.0, "주소-" + name));
        jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?", literal(embedding), place.getId());
        return place;
    }

    private static GooglePlacesNearbySearchResponse.Place raw(String googlePlaceId, String name) {
        return new GooglePlacesNearbySearchResponse.Place(googlePlaceId,
                new GooglePlacesNearbySearchResponse.Place.DisplayName(name), List.of("restaurant"),
                4.0, 100, null, new GooglePlacesNearbySearchResponse.Place.Location(37.5, 127.0), "주소-" + name);
    }

    private void kakaoSaved(User owner, String googlePlaceId, String kakaoCategory) {
        ProcessingJob job = jobs.save(new ProcessingJob(owner, "https://example.org/video", SourcePlatform.YOUTUBE));
        SavedPlace saved = new SavedPlace(job, owner, "저장", null, null, 37.5, 127.0, null, null,
                null, null, null, kakaoCategory, null);
        saved.applyOpeningHours(googlePlaceId, null);
        savedPlaces.save(saved);
    }

    /** 사용자·신호와 Google 검색 결과. 기존 후보(카탈로그·임베딩 있음)와 새 후보(카탈로그에 없음)를 번갈아 둔다. */
    private record Neighborhood(User user, List<GooglePlacesNearbySearchResponse.Place> raw,
                                Map<String, Long> existingIds, List<String> newIds) {
    }

    private Neighborhood neighborhood(String label) {
        String run = label + "-" + UUID.randomUUID().toString().substring(0, 8);
        float[][] s = new float[6][];
        User user = users.save(new User("google", "fv-" + run, "fv-" + run, null));
        List<UserPreferenceSignal> rows = new ArrayList<>();
        for (int i = 0; i < s.length; i++) {
            s[i] = randomUnit();
            rows.add(new UserPreferenceSignal(user, stored("신호-" + run + "-" + i, s[i]), SignalType.BOOKMARK));
        }
        signals.saveAll(rows);

        List<GooglePlacesNearbySearchResponse.Place> raw = new ArrayList<>();
        Map<String, Long> existingIds = new LinkedHashMap<>();
        List<String> newIds = new ArrayList<>();
        for (int i = 0; i < Math.max(EXISTING, NEW); i++) {
            if (i < EXISTING) {
                // 기존 후보: 신호와 무관한 벡터 — 개인화 점수가 0 근처라 새 후보보다 뒤로 간다.
                Place existing = stored("기존-" + run + "-" + i, randomUnit());
                existingIds.put(existing.getGooglePlaceId(), existing.getId());
                raw.add(raw(existing.getGooglePlaceId(), existing.getName()));
            }
            if (i < NEW) {
                // 새 후보: 신호 근처 벡터 — 이번 요청에서 임베딩을 만든 뒤 개인화를 다시 읽어야 점수가 생긴다.
                String name = "신규-" + run + "-" + i;
                vectorsByName.put(name, mix(s[i % s.length], randomUnit()));
                newIds.add("fv-" + name);
                raw.add(raw("fv-" + name, name));
            }
        }
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any()))
                .thenReturn(new GooglePlacesNearbySearchResponse(raw));
        return new Neighborhood(user, raw, existingIds, newIds);
    }

    /** 실행 전: 새 후보는 카탈로그에 없고 기존 후보는 좌표가 있다 — upsertAll이 prefetched 쓰기 경로를 탄다. */
    private void assertFirstVisit(Neighborhood n) {
        assertThat(places.findByGooglePlaceIdIn(n.newIds())).isEmpty();
        List<Place> existing = places.findByGooglePlaceIdIn(List.copyOf(n.existingIds().keySet()));
        assertThat(existing).hasSize(EXISTING)
                .allSatisfy(p -> assertThat(p.getLatitude()).isNotNull())
                .allSatisfy(p -> assertThat(p.getLongitude()).isNotNull());
    }

    /** 실행 뒤: 새 후보가 모두 들어갔고 걸러지지 않은 새 후보의 임베딩이 저장됐다. 다음 실행을 위해 새 후보 행을 지운다. */
    private void assertInsertedThenForget(Neighborhood n, int embedded) {
        List<Place> inserted = places.findByGooglePlaceIdIn(n.newIds());
        assertThat(inserted).hasSize(NEW);
        List<Long> ids = inserted.stream().map(Place::getId).toList();
        assertThat(places.findIdsWithEmbedding(ids)).hasSize(embedded);
        jdbc.update("DELETE FROM places WHERE google_place_id IN ("
                + n.newIds().stream().map(id -> "'" + id + "'").collect(Collectors.joining(",")) + ")");
    }

    private void clearLogs() {
        factsReturned.clear();
        knownCalls.clear();
        scoreCalls.clear();
        embedBatches.clear();
    }

    /** 새 후보 id는 실행마다 새로 매겨지므로 비우고, 기존 후보 id는 그대로 비교한다. */
    private static List<AlternativeCandidate> comparable(List<AlternativeCandidate> list, List<String> newIds) {
        return list.stream().map(c -> new AlternativeCandidate(
                newIds.contains(c.googlePlaceId()) ? null : c.placeId(), c.googlePlaceId(), c.name(), c.category(),
                c.rating(), c.userRatingCount(), c.latitude(), c.longitude(), c.address(), c.distanceToNextKm(),
                c.estimatedTravelMinutes(), c.isCongestionAvailable(), c.congestionLevel(), c.recommendationReason()))
                .toList();
    }

    // ---- 테스트 ----

    @Test
    void 처음_보는_동네의_빈_시간_추천은_묶음_경로와_이전_경로의_후보_순서_점수가_같다() {
        Neighborhood n = neighborhood("gap");
        // 새 후보 하나는 내 저장 장소의 카카오 분류가 병원이라 빠진다 — 카카오 줄도 묶음 조회에서 읽는다.
        String hospital = n.newIds().get(2);
        kakaoSaved(n.user(), hospital, "의료,건강 > 병원");
        Trip trip = trips.save(new Trip(n.user(), "첫 방문", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        TripPlace only = new TripPlace(day, "숙소 앞", "서울", "cafe", 37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null);
        only.applyDetails(LocalTime.of(9, 0), LocalTime.of(10, 0), null, null);
        tripPlaces.save(only);

        assertFirstVisit(n);
        legacy = true;
        clearLogs();
        List<AlternativeCandidate> before = gapRecommendationService.findGaps(n.user().getId(), trip.getId(), 1)
                .orElseThrow().getFirst().recommendations();
        List<String> beforeScores = List.copyOf(scoreCalls);
        assertThat(factsReturned).containsExactly(false);
        assertThat(knownCalls).containsExactly("null");
        assertThat(embedBatches).containsExactly(NEW - 1);
        assertInsertedThenForget(n, NEW - 1);

        assertFirstVisit(n);
        legacy = false;
        clearLogs();
        long logs = googleLogRows();
        List<AlternativeCandidate> after = gapRecommendationService.findGaps(n.user().getId(), trip.getId(), 1)
                .orElseThrow().getFirst().recommendations();
        // T84 묶음 문장은 카탈로그에 없는 후보가 있어 이전 경로(upsertAll·find)로 넘겼다. 호출 기록은 그 문장에서 한 줄 저장됐다.
        assertThat(knownCalls).containsExactly("partial");
        assertThat(googleLogRows() - logs).isEqualTo(1);
        // 묶음 조회가 값을 돌려줬고, 새 후보 4곳의 임베딩을 만들었으므로 저장 뒤 개인화를 다시 읽었다(scoresFrom 아님).
        assertThat(factsReturned).containsExactly(true);
        assertThat(embedBatches).containsExactly(NEW - 1);
        assertThat(scoreCalls).hasSize(1).allMatch(call -> call.startsWith("personalizationScores "));

        // 후보별 개인화 점수(비트)와 응답(후보·순서·필드)이 이전 경로와 같다.
        assertThat(scoreCalls).isEqualTo(beforeScores);
        assertThat(comparable(after, n.newIds())).isEqualTo(comparable(before, n.newIds()));
        // 비교가 의미 있는지: 카카오 분류가 병원인 새 후보는 빠졌고, 순서가 개인화로 Google 순서와 달라져 새 후보가 맨 앞이다.
        assertThat(after).hasSize(EXISTING + NEW - 1).noneMatch(c -> c.googlePlaceId().equals(hospital));
        assertThat(after.getFirst().googlePlaceId()).isIn(n.newIds());
        assertThat(after.stream().map(AlternativeCandidate::googlePlaceId).toList())
                .isNotEqualTo(n.raw().stream().map(GooglePlacesNearbySearchResponse.Place::id)
                        .filter(id -> !id.equals(hospital)).toList());
        assertThat(after.stream().filter(c -> n.existingIds().containsKey(c.googlePlaceId()))
                .collect(Collectors.toMap(AlternativeCandidate::googlePlaceId, AlternativeCandidate::placeId)))
                .isEqualTo(n.existingIds());
    }

    @Test
    void 처음_보는_동네의_대안_장소는_묶음_경로와_이전_경로의_후보_순서_점수_이유가_같다() {
        Neighborhood n = neighborhood("alt");
        Trip trip = trips.save(new Trip(n.user(), "첫 방문 대안", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        TripPlace target = tripPlaces.save(new TripPlace(day, "원본", "서울", "restaurant",
                37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null));
        AlternativeFilter filter = new AlternativeFilter(null, null, null, null, null);

        assertFirstVisit(n);
        legacy = true;
        clearLogs();
        List<AlternativeCandidate> before = alternativeFinderService.findAlternatives(n.user(), target.getId(), filter)
                .orElseThrow();
        List<String> beforeScores = List.copyOf(scoreCalls);
        assertThat(factsReturned).containsExactly(false);
        assertThat(knownCalls).containsExactly("null");
        assertThat(embedBatches).containsExactly(NEW);
        assertInsertedThenForget(n, NEW);

        assertFirstVisit(n);
        legacy = false;
        clearLogs();
        long logs = googleLogRows();
        List<AlternativeCandidate> after = alternativeFinderService.findAlternatives(n.user(), target.getId(), filter)
                .orElseThrow();
        assertThat(knownCalls).containsExactly("partial");
        assertThat(googleLogRows() - logs).isEqualTo(1);
        assertThat(factsReturned).containsExactly(true);
        assertThat(embedBatches).containsExactly(NEW);
        assertThat(scoreCalls).hasSize(1).allMatch(call -> call.startsWith("personalizationScores "));

        // 후보별 개인화 점수(비트)와 응답(후보·순서·필드·이유 문구)이 이전 경로와 같다.
        assertThat(scoreCalls).isEqualTo(beforeScores);
        assertThat(comparable(after, n.newIds())).isEqualTo(comparable(before, n.newIds()));
        // 비교가 의미 있는지: 상위 두 곳이 새 후보이고 이유에 개인화 문구가 있다(새로 만든 임베딩으로 읽은 점수).
        assertThat(after).hasSize(EXISTING + NEW);
        assertThat(after.subList(0, 2)).allSatisfy(c -> {
            assertThat(c.googlePlaceId()).isIn(n.newIds());
            assertThat(c.recommendationReason()).isEqualTo("같은 종류의 음식점이에요 · 취향과 비슷해요");
        });
        assertThat(Set.copyOf(after.stream().map(AlternativeCandidate::googlePlaceId).toList()))
                .containsAll(n.existingIds().keySet()).containsAll(n.newIds());
    }

    private long googleLogRows() {
        return jdbc.queryForObject("SELECT count(*) FROM api_call_logs WHERE provider = 'google-places' "
                + "AND operation = 'nearby-search-alternative' AND success", Long.class);
    }

    /** "메서드 후보:점수비트,..."에서 메서드 이름을 뺀다 — 이전 경로(personalizationScores)와 한 문장 경로(scoresFrom)의 점수 비교용. */
    private static List<String> scoresOnly(List<String> calls) {
        return calls.stream().map(call -> call.substring(call.indexOf(' ') + 1)).toList();
    }

    @Test
    void 이미_본_동네의_빈_시간_추천은_한_문장_경로와_이전_경로의_후보_순서_점수가_같다() {
        Neighborhood n = neighborhood("gap-known");
        String hospital = n.newIds().get(2);
        kakaoSaved(n.user(), hospital, "의료,건강 > 병원");
        Trip trip = trips.save(new Trip(n.user(), "다시 방문", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        TripPlace only = new TripPlace(day, "숙소 앞", "서울", "cafe", 37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null);
        only.applyDetails(LocalTime.of(9, 0), LocalTime.of(10, 0), null, null);
        tripPlaces.save(only);
        // 한 번 열어 새 후보를 카탈로그에 넣고 임베딩을 만든다. 병원인 후보는 걸러져 임베딩이 없다 — 이미 본 동네에도
        // 임베딩 없는 후보가 섞인 경우다.
        legacy = true;
        gapRecommendationService.findGaps(n.user().getId(), trip.getId(), 1);

        clearLogs();
        List<AlternativeCandidate> before = gapRecommendationService.findGaps(n.user().getId(), trip.getId(), 1)
                .orElseThrow().getFirst().recommendations();
        List<String> beforeScores = List.copyOf(scoreCalls);
        assertThat(knownCalls).containsExactly("null");
        assertThat(factsReturned).containsExactly(false);
        assertThat(embedBatches).isEmpty();

        legacy = false;
        clearLogs();
        long logs = googleLogRows();
        List<AlternativeCandidate> after = gapRecommendationService.findGaps(n.user().getId(), trip.getId(), 1)
                .orElseThrow().getFirst().recommendations();
        // 한 문장으로 끝났다: 모두 카탈로그에 있어 이전 경로(find)를 부르지 않고, 새 임베딩이 없어 읽은 줄로 점수를 낸다.
        assertThat(knownCalls).containsExactly("complete");
        assertThat(factsReturned).isEmpty();
        assertThat(embedBatches).isEmpty();
        assertThat(scoreCalls).hasSize(1).allMatch(call -> call.startsWith("scoresFrom "));
        assertThat(googleLogRows() - logs).isEqualTo(1);

        assertThat(scoresOnly(scoreCalls)).isEqualTo(scoresOnly(beforeScores));
        assertThat(after).isEqualTo(before);
        // 비교가 의미 있는지: 카카오 분류로 병원이 빠졌고, 개인화로 새 후보가 맨 앞이다.
        assertThat(after).hasSize(EXISTING + NEW - 1).noneMatch(c -> c.googlePlaceId().equals(hospital));
        assertThat(after.getFirst().googlePlaceId()).isIn(n.newIds());
    }

    @Test
    void 이미_본_동네의_대안_장소는_한_문장_경로와_이전_경로의_후보_순서_점수_이유가_같다() {
        Neighborhood n = neighborhood("alt-known");
        Trip trip = trips.save(new Trip(n.user(), "다시 방문 대안", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        TripPlace target = tripPlaces.save(new TripPlace(day, "원본", "서울", "restaurant",
                37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null));
        AlternativeFilter filter = new AlternativeFilter(null, null, null, null, null);
        legacy = true;
        alternativeFinderService.findAlternatives(n.user(), target.getId(), filter);

        clearLogs();
        List<AlternativeCandidate> before = alternativeFinderService.findAlternatives(n.user(), target.getId(), filter)
                .orElseThrow();
        List<String> beforeScores = List.copyOf(scoreCalls);
        assertThat(knownCalls).containsExactly("null");
        assertThat(embedBatches).isEmpty();

        legacy = false;
        clearLogs();
        long logs = googleLogRows();
        List<AlternativeCandidate> after = alternativeFinderService.findAlternativesForUserId(
                n.user().getId(), target.getId(), filter).orElseThrow();
        assertThat(knownCalls).containsExactly("complete");
        assertThat(factsReturned).isEmpty();
        assertThat(embedBatches).isEmpty();
        assertThat(scoreCalls).hasSize(1).allMatch(call -> call.startsWith("scoresFrom "));
        assertThat(googleLogRows() - logs).isEqualTo(1);

        assertThat(scoresOnly(scoreCalls)).isEqualTo(scoresOnly(beforeScores));
        assertThat(after).isEqualTo(before);
        assertThat(after).hasSize(EXISTING + NEW);
        assertThat(after.subList(0, 2)).allSatisfy(c -> {
            assertThat(c.googlePlaceId()).isIn(n.newIds());
            assertThat(c.recommendationReason()).isEqualTo("같은 종류의 음식점이에요 · 취향과 비슷해요");
        });
    }
}

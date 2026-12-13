package com.trova.backend.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.embedding.GeminiEmbeddingClient;
import com.trova.backend.embedding.GeminiTextClient;
import com.trova.backend.entity.ApiCallLog;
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
import com.trova.backend.repository.ApiCallLogJdbcRepository;
import com.trova.backend.repository.CandidateFactsJdbcRepository;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserPreferenceSignalRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.service.ApiCallLogService;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * T82: 빈 시간 추천·대안 장소 응답 시간을 지키는 상한 테스트(실제 PostgreSQL 17 + pgvector).
 * DB 왕복 수(문장 실행 + 커밋·롤백), 개인화 SQL의 places 재훑기, 묶음 사실 조회가 따로 조회와 같은지를 잡는다.
 * H2에는 vector 형이 없어 개인화·임베딩 확인 SQL이 실패하고 폴백하므로 이 숫자들은 컨테이너에서만 의미가 있다.
 * Docker가 없으면 건너뛴다(실행할 때 건너뜀 0을 따로 확인한다).
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=create",
        "app.quota.place-calls-per-day=100000000"})
@AutoConfigureMockMvc
@Import(GapLatencyGuardTest.CountingConfig.class)
@DirtiesContext
class GapLatencyGuardTest {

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

    static final int DIMENSIONS = 768;

    // ---- DB 왕복 세기 ----

    /** 문장 실행과 커밋·롤백·저장점(드라이버가 DB에 바로 보내는 호출)을 센다. setAutoCommit·close는 왕복이 아니라 빼고 센다. */
    static final class RoundTrips {
        static volatile boolean counting;
        static final List<String> CALLS = Collections.synchronizedList(new ArrayList<>());
        static final Set<String> EXEC = Set.of("execute", "executeQuery", "executeUpdate", "executeBatch",
                "executeLargeUpdate", "executeLargeBatch");
        static final Set<String> CONN = Set.of("commit", "rollback", "setSavepoint", "releaseSavepoint");

        @SuppressWarnings("unchecked")
        static <T> T wrap(T target, Class<T> iface, String sql) {
            return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, new Handler(target, sql));
        }

        record Handler(Object target, String sql) implements InvocationHandler {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                String name = method.getName();
                if (method.getDeclaringClass() == Object.class) {
                    return switch (name) {
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> "counted:" + target;
                    };
                }
                if (name.equals("unwrap") && args[0] instanceof Class<?> type && type.isInstance(target)) {
                    return target;
                }
                if (name.equals("isWrapperFor") && args[0] instanceof Class<?> type && type.isInstance(target)) {
                    return true;
                }
                if (counting) {
                    if (EXEC.contains(name)) {
                        CALLS.add("exec:" + (sql != null ? sql : args != null && args.length > 0 ? args[0] : ""));
                    } else if (CONN.contains(name) && target instanceof Connection) {
                        CALLS.add("conn:" + name);
                    }
                }
                Object result;
                try {
                    result = method.invoke(target, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
                if (result instanceof Connection connection && name.equals("getConnection")) {
                    return wrap(connection, Connection.class, null);
                }
                if (result instanceof PreparedStatement statement && name.startsWith("prepare")) {
                    return wrap(statement, PreparedStatement.class, (String) args[0]);
                }
                if (result instanceof Statement statement && name.equals("createStatement")) {
                    return wrap(statement, Statement.class, null);
                }
                return result;
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CountingConfig {
        @Bean
        static BeanPostProcessor countingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource dataSource && !Proxy.isProxyClass(bean.getClass())) {
                        return RoundTrips.wrap(dataSource, DataSource.class, null);
                    }
                    return bean;
                }
            };
        }
    }

    @MockitoBean private GooglePlacesApiClient googlePlacesApiClient;
    @MockitoBean private GeminiEmbeddingClient geminiEmbeddingClient;
    @MockitoBean private GeminiTextClient geminiTextClient;

    @Autowired private MockMvc mvc;
    @Autowired private JwtService jwt;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private UserRepository users;
    @Autowired private PlaceRepository places;
    @Autowired private UserPreferenceSignalRepository signals;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private SavedPlaceRepository savedPlaces;
    @Autowired private ProcessingJobRepository jobs;
    @Autowired private CandidateFactsJdbcRepository candidateFacts;
    @Autowired private ApiCallLogService apiCallLogService;
    @Autowired private ApiCallLogJdbcRepository apiCallLogJdbcRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private final Random random = new Random(82);
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void pgvector() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768)");
        when(geminiEmbeddingClient.embedBatch(any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            return Optional.of(texts.stream().map(t -> randomUnit()).toList());
        });
        when(geminiTextClient.generate(any())).thenReturn(Optional.empty());
    }

    private synchronized float[] randomUnit() {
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

    private static String literal(float[] v) {
        return "[" + IntStream.range(0, v.length).mapToObj(i -> String.valueOf(v[i])).collect(Collectors.joining(",")) + "]";
    }

    private List<Place> catalog(String prefix, int count) {
        List<Place> saved = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String id = prefix + "-" + i;
            saved.add(new Place(id, "이름-" + id, i % 2 == 0 ? "cafe" : "tourist_attraction",
                    3.0 + (i % 3) * 0.5, 10 * (i % 3 + 1), null, 37.5, 127.0, "주소-" + id));
        }
        saved = places.saveAll(saved);
        List<Object[]> args = new ArrayList<>();
        for (Place place : saved) {
            args.add(new Object[] {literal(randomUnit()), place.getId()});
        }
        jdbc.batchUpdate("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?", args);
        return saved;
    }

    private User userWithSignals(int count) {
        String name = "t82-" + UUID.randomUUID();
        User user = users.save(new User("google", name, name, null));
        List<UserPreferenceSignal> rows = new ArrayList<>();
        for (Place place : catalog("sig-" + name, count)) {
            rows.add(new UserPreferenceSignal(user, place, SignalType.BOOKMARK));
        }
        signals.saveAll(rows);
        return user;
    }

    private static GooglePlacesNearbySearchResponse.Place raw(Place place) {
        return new GooglePlacesNearbySearchResponse.Place(place.getGooglePlaceId(),
                new GooglePlacesNearbySearchResponse.Place.DisplayName(place.getName()), List.of(place.getCategory()),
                place.getRating(), place.getUserRatingCount(), null,
                new GooglePlacesNearbySearchResponse.Place.Location(place.getLatitude(), place.getLongitude()),
                place.getAddress());
    }

    private Trip trip(User user, String... slots) {
        Trip trip = trips.save(new Trip(user, "T82", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        for (int i = 0; i < slots.length; i++) {
            String[] parts = slots[i].split("-");
            TripPlace place = new TripPlace(day, "장소" + (i + 1), "서울", "cafe", 37.5 + i * 0.01, 127.0,
                    null, null, i + 1, PlaceSource.NORMAL, null);
            place.applyDetails(LocalTime.parse(parts[0]), LocalTime.parse(parts[1]), null, null);
            tripPlaces.save(place);
        }
        return trip;
    }

    private void kakaoSaved(User owner, String googlePlaceId) {
        ProcessingJob job = jobs.save(new ProcessingJob(owner, "https://example.org/video", SourcePlatform.YOUTUBE));
        SavedPlace saved = new SavedPlace(job, owner, "카페", null, null, 37.5, 127.0, null, null,
                null, null, null, "음식점 > 카페", null);
        saved.applyOpeningHours(googlePlaceId, null);
        savedPlaces.save(saved);
    }

    private List<String> roundTrips(String uri, User user) throws Exception {
        String bearer = "Bearer " + jwt.issue(user);
        mvc.perform(get(uri).header("Authorization", bearer)).andReturn(); // 예열: 사용자 확인 메모리·카탈로그
        RoundTrips.CALLS.clear();
        RoundTrips.counting = true;
        MvcResult result;
        try {
            result = mvc.perform(get(uri).header("Authorization", bearer)).andReturn();
        } finally {
            RoundTrips.counting = false;
        }
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.size()).isPositive();
        synchronized (RoundTrips.CALLS) {
            return new ArrayList<>(RoundTrips.CALLS);
        }
    }

    @Test
    void 빈_시간_1개_요청의_DB_왕복은_여행_조회_1번과_Google_뒤_1번이다() throws Exception {
        User user = userWithSignals(30);
        List<Place> candidates = catalog("gap1-" + UUID.randomUUID(), 20);
        kakaoSaved(user, candidates.get(3).getGooglePlaceId());
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            RoundTrips.CALLS.add("google");
            return new GooglePlacesNearbySearchResponse(candidates.stream().map(GapLatencyGuardTest::raw).toList());
        });
        Trip trip = trip(user, "09:00-10:00");
        long logsBefore = googleLogRows();

        List<String> calls = roundTrips("/api/trips/" + trip.getId() + "/days/1/gap-recommendations", user);

        // T82 전: 문장 6번(여행 장소·호출 기록·카탈로그·카카오·임베딩 확인·개인화) + 커밋 2번(호출 기록·카탈로그) = 8번.
        // T82: 4번(여행 장소·호출 기록·카탈로그·카카오+임베딩+개인화 묶음). T84: Google 뒤 넷을 한 문장으로 — 2번.
        assertThat(calls).as(String.join("\n", calls)).hasSize(3);
        assertThat(calls.get(1)).isEqualTo("google");
        assertThat(calls.get(2)).contains("INSERT INTO api_call_logs").contains("FROM places p").contains("saved_places");
        assertThat(calls).noneMatch(call -> call.startsWith("conn:"));
        // 예열 요청과 잰 요청 모두 Google 호출 기록이 한 줄씩 남는다(묶음 문장 안 INSERT).
        assertThat(googleLogRows() - logsBefore).isEqualTo(2);
    }

    private long googleLogRows() {
        return jdbc.queryForObject("SELECT count(*) FROM api_call_logs WHERE provider = 'google-places' "
                + "AND operation = 'nearby-search-alternative' AND success", Long.class);
    }

    @Test
    void 대안_장소_요청의_DB_왕복은_Google_앞_1번과_뒤_1번이다() throws Exception {
        User user = userWithSignals(30);
        List<Place> candidates = catalog("alt-" + UUID.randomUUID(), 20);
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any()))
                .thenReturn(new GooglePlacesNearbySearchResponse(candidates.stream().map(GapLatencyGuardTest::raw).toList()));
        Trip trip = trips.save(new Trip(user, "T82 대안", null, null));
        Itinerary day = itineraries.save(new Itinerary(trip, 1, null));
        Long target = tripPlaces.save(new TripPlace(day, "원본", "서울", "cafe",
                37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null)).getId();
        AtomicInteger googleCalls = new AtomicInteger();
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            googleCalls.incrementAndGet();
            RoundTrips.CALLS.add("google");
            return new GooglePlacesNearbySearchResponse(candidates.stream().map(GapLatencyGuardTest::raw).toList());
        });

        long logsBefore = googleLogRows();
        List<String> calls = roundTrips("/api/trip-places/" + target + "/alternatives", user);

        List<String> beforeGoogle = calls.subList(0, calls.indexOf("google"));
        List<String> afterGoogle = calls.subList(calls.lastIndexOf("google") + 1, calls.size());
        // T82 전: Google 뒤 문장 5번(호출 기록·카탈로그·여행 장소·임베딩 확인·개인화) + 커밋 2번 = 7번. T82: 4번.
        // T84: Google 앞의 사용자 행(트랜잭션)·대상 장소 findById(트랜잭션) = 문장 2 + 커밋 2를 여행 장소 한 SQL로,
        // Google 뒤는 호출 기록·카탈로그·임베딩 유무·개인화를 한 문장으로.
        assertThat(beforeGoogle).as(String.join("\n", calls)).hasSize(1);
        assertThat(beforeGoogle.get(0)).contains("trip_places").doesNotContain("from users");
        assertThat(afterGoogle).as(String.join("\n", calls)).hasSize(1);
        assertThat(afterGoogle.get(0)).contains("INSERT INTO api_call_logs").contains("FROM places p");
        assertThat(calls).noneMatch(call -> call.startsWith("conn:"));
        assertThat(googleLogRows() - logsBefore).isEqualTo(2);
    }

    @Test
    void 묶음_사실_조회는_따로_조회한_카카오_임베딩_개인화와_줄_순서_유사도_비트가_같다() {
        // 신호: 보통 20개 + 같은 장소 두 번 + 0 벡터(NaN) + 임베딩 없는 장소. 후보: 보통 + 신호와 같은 벡터(거리 동점) + 0 벡터 + 임베딩 없음.
        User user = userWithSignals(20);
        List<Place> extraSignalPlaces = catalog("sig-extra-" + UUID.randomUUID(), 3);
        jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?",
                literal(new float[DIMENSIONS]), extraSignalPlaces.get(1).getId());
        jdbc.update("UPDATE places SET embedding = NULL WHERE id = ?", extraSignalPlaces.get(2).getId());
        signals.saveAll(List.of(
                new UserPreferenceSignal(user, extraSignalPlaces.get(0), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(0), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(1), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(2), SignalType.BOOKMARK)));
        List<Place> candidates = catalog("facts-" + UUID.randomUUID(), 12);
        jdbc.update("UPDATE places SET embedding = (SELECT embedding FROM places WHERE id = ?) WHERE id IN (?, ?)",
                extraSignalPlaces.get(0).getId(), candidates.get(0).getId(), candidates.get(1).getId());
        jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?",
                literal(new float[DIMENSIONS]), candidates.get(2).getId());
        jdbc.update("UPDATE places SET embedding = NULL WHERE id = ?", candidates.get(3).getId());
        kakaoSaved(user, candidates.get(4).getGooglePlaceId());
        kakaoSaved(user, candidates.get(4).getGooglePlaceId());
        kakaoSaved(user, candidates.get(5).getGooglePlaceId());
        User noSignals = userWithSignals(0);

        List<Long> ids = candidates.stream().map(Place::getId).toList();
        List<String> googleIds = candidates.stream().map(Place::getGooglePlaceId).toList();
        for (User who : List.of(user, noSignals)) {
            for (List<Long> subset : List.of(ids, ids.subList(0, 4), List.of(ids.get(3)))) {
                CandidateFactsJdbcRepository.CandidateFacts facts = candidateFacts.find(who.getId(), subset, googleIds);
                assertThat(Set.copyOf(facts.kakaoCategories()))
                        .isEqualTo(Set.copyOf(savedPlaces.findKakaoCategories(who.getId(), googleIds)));
                assertThat(facts.embeddedIds()).isEqualTo(Set.copyOf(places.findIdsWithEmbedding(subset)));
                List<String> expected = signals.findCandidateSimilarities(who.getId(), subset).stream()
                        .map(r -> r.getCandidateId() + ":" + Double.doubleToRawLongBits(r.getSimilarity())).toList();
                List<String> actual = facts.similarities().stream()
                        .map(r -> r.candidateId() + ":" + Double.doubleToRawLongBits(r.similarity())).toList();
                assertThat(actual).isEqualTo(expected);
                if (who == user && subset == ids) {
                    // 신호 있는 사용자·후보 12개: 임베딩 있는 후보 11개 × top-5, NaN(0 벡터 후보) 줄 포함.
                    assertThat(actual).hasSize(55);
                    assertThat(facts.kakaoCategories()).hasSize(2);
                }
            }
            assertThat(candidateFacts.find(who.getId(), ids, List.of()).kakaoCategories()).isEmpty();
        }
    }

    /** 카탈로그 행에서 응답·필터·점수가 쓰는 칸(엔티티 비교 — 지연 컬렉션은 빼고). */
    private static List<Object> columns(Place p) {
        return Arrays.asList(p.getId(), p.getGooglePlaceId(), p.getName(), p.getCategory(), p.getMood(), p.getSpace(),
                p.getSpaceTaggedAt(), p.getRating(), p.getUserRatingCount(), p.getPriceLevel(), p.getLatitude(), p.getLongitude(),
                p.getAddress(), p.getLastSyncedAt(), p.getReviewSummary(), p.getReviewSummaryGeneratedAt(), p.getPhone(),
                p.getPhoneCheckedAt());
    }

    @Test
    void 카탈로그_사실_한_문장_조회는_따로_조회한_카탈로그_행_카카오_임베딩_개인화와_같다() {
        // 묶음 사실 조회 동등성 테스트와 같은 구성: 중복 신호·0 벡터(NaN)·임베딩 없는 신호, 동점 벡터·0 벡터·임베딩 없는 후보.
        User user = userWithSignals(20);
        List<Place> extraSignalPlaces = catalog("known-extra-" + UUID.randomUUID(), 3);
        jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?",
                literal(new float[DIMENSIONS]), extraSignalPlaces.get(1).getId());
        jdbc.update("UPDATE places SET embedding = NULL WHERE id = ?", extraSignalPlaces.get(2).getId());
        signals.saveAll(List.of(
                new UserPreferenceSignal(user, extraSignalPlaces.get(0), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(0), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(1), SignalType.BOOKMARK),
                new UserPreferenceSignal(user, extraSignalPlaces.get(2), SignalType.BOOKMARK)));
        List<Place> candidates = catalog("known-" + UUID.randomUUID(), 12);
        jdbc.update("UPDATE places SET embedding = (SELECT embedding FROM places WHERE id = ?) WHERE id IN (?, ?)",
                extraSignalPlaces.get(0).getId(), candidates.get(0).getId(), candidates.get(1).getId());
        jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?",
                literal(new float[DIMENSIONS]), candidates.get(2).getId());
        jdbc.update("UPDATE places SET embedding = NULL WHERE id = ?", candidates.get(3).getId());
        // 좌표 없는 행·공간 태그 있는 행도 엔티티 칸이 같은지 본다.
        jdbc.update("UPDATE places SET latitude = NULL, longitude = NULL WHERE id = ?", candidates.get(6).getId());
        jdbc.update("UPDATE places SET space = 'INDOOR', space_tagged_at = now(), mood = '조용한' WHERE id = ?", candidates.get(7).getId());
        kakaoSaved(user, candidates.get(4).getGooglePlaceId());
        kakaoSaved(user, candidates.get(4).getGooglePlaceId());
        kakaoSaved(user, candidates.get(5).getGooglePlaceId());
        User noSignals = userWithSignals(0);

        for (User who : List.of(user, noSignals)) {
            for (List<Place> subset : List.of(candidates, candidates.subList(0, 4), List.of(candidates.get(3)))) {
                List<Long> ids = subset.stream().map(Place::getId).toList();
                List<String> googleIds = subset.stream().map(Place::getGooglePlaceId).toList();
                CandidateFactsJdbcRepository.KnownCandidates known = candidateFacts.findKnown(who.getId(), googleIds, true, null);
                CandidateFactsJdbcRepository.CandidateFacts separate = candidateFacts.find(who.getId(), ids, googleIds);

                Map<String, List<Object>> expectedRows = new HashMap<>();
                places.findByGooglePlaceIdIn(googleIds).forEach(p -> expectedRows.put(p.getGooglePlaceId(), columns(p)));
                Map<String, List<Object>> actualRows = new HashMap<>();
                known.placesByGoogleId().forEach((id, p) -> actualRows.put(id, columns(p)));
                assertThat(actualRows).isEqualTo(expectedRows);
                assertThat(Set.copyOf(known.facts().kakaoCategories())).isEqualTo(Set.copyOf(separate.kakaoCategories()));
                assertThat(known.facts().kakaoCategories()).hasSameSizeAs(separate.kakaoCategories());
                assertThat(known.facts().embeddedIds()).isEqualTo(separate.embeddedIds());
                List<String> expected = separate.similarities().stream()
                        .map(r -> r.candidateId() + ":" + Double.doubleToRawLongBits(r.similarity())).toList();
                List<String> actual = known.facts().similarities().stream()
                        .map(r -> r.candidateId() + ":" + Double.doubleToRawLongBits(r.similarity())).toList();
                assertThat(actual).isEqualTo(expected);
                if (who == user && subset == candidates) {
                    assertThat(actual).hasSize(55);
                    assertThat(actual).anyMatch(s -> s.endsWith(":" + Double.doubleToRawLongBits(Double.NaN)));
                    assertThat(known.facts().kakaoCategories()).hasSize(2);
                }
            }
            assertThat(candidateFacts.findKnown(who.getId(), List.of(candidates.get(4).getGooglePlaceId()), false, null)
                    .facts().kakaoCategories()).isEmpty();
        }
        // 카탈로그에 없는 ID는 돌려주지 않는다(호출자가 이전 경로로 간다).
        assertThat(candidateFacts.findKnown(user.getId(), List.of(candidates.get(0).getGooglePlaceId(), "없는-" + UUID.randomUUID()),
                true, null).placesByGoogleId()).containsOnlyKeys(candidates.get(0).getGooglePlaceId());
    }

    @Test
    void 카탈로그_사실_한_문장_조회의_호출_기록은_따로_저장한_줄과_같고_바깥_트랜잭션에서는_시도하지_않는다() {
        Place candidate = catalog("known-log-" + UUID.randomUUID(), 1).getFirst();
        User user = userWithSignals(0);
        jdbc.update("DELETE FROM api_call_logs WHERE operation = 'known-log-test'");
        LocalDateTime at = LocalDateTime.of(2026, 12, 11, 12, 0, 0, 123_000_000);
        candidateFacts.findKnown(user.getId(), List.of(candidate.getGooglePlaceId()), true,
                new CandidateFactsJdbcRepository.CallLogRow("google-places", "known-log-test", 87, at));
        apiCallLogService.storePending(new CandidateFactsJdbcRepository.CallLogRow("google-places", "known-log-test", 87, at));
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT provider, operation, job_id, latency_ms, success, error_message, "
                + "prompt_tokens, response_tokens, total_tokens, attempts, waited_ms FROM api_call_logs WHERE operation = 'known-log-test'");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).isEqualTo(rows.get(1));
        assertThat(rows.get(0)).containsEntry("latency_ms", 87L).containsEntry("success", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_call_logs WHERE operation = 'known-log-test' "
                + "AND created_at = ?", Long.class, Timestamp.valueOf(at))).isEqualTo(1);

        // 바깥 트랜잭션이 있으면 자기 연결에서 자동 커밋으로 도는 이 조회를 섞지 않는다 — null(호출자는 이전 경로).
        Object inTransaction = new TransactionTemplate(transactionManager)
                .execute(status -> candidateFacts.findKnown(user.getId(), List.of(candidate.getGooglePlaceId()), true, null));
        assertThat(inTransaction).isNull();
    }

    @Test
    void 한_문장_조회의_호출_기록_시각은_이전_경로와_마이크로초_반올림까지_같다() {
        Place candidate = catalog("known-at-" + UUID.randomUUID(), 1).getFirst();
        User user = userWithSignals(0);
        List<LocalDateTime> edges = List.of(
                LocalDateTime.of(2026, 12, 11, 12, 0, 0, 123_456_500),   // 0.5µs → 올림
                LocalDateTime.of(2026, 12, 11, 12, 0, 0, 123_456_499),   // 내림
                LocalDateTime.of(2026, 12, 11, 12, 0, 59, 999_999_500),  // 올리면 다음 분
                LocalDateTime.of(2026, 12, 31, 23, 59, 59, 999_999_999), // 올리면 다음 해
                LocalDateTime.of(2026, 12, 11, 12, 0, 0, 0),
                LocalDateTime.of(2026, 12, 11, 12, 0, 0, 100));
        for (LocalDateTime at : edges) {
            jdbc.update("DELETE FROM api_call_logs WHERE operation IN ('at-new', 'at-old')");
            candidateFacts.findKnown(user.getId(), List.of(candidate.getGooglePlaceId()), true,
                    new CandidateFactsJdbcRepository.CallLogRow("google-places", "at-new", 1, at));
            // 이전 경로: ApiCallLogJdbcRepository.insertCopies(setTimestamp(Timestamp.valueOf(createdAt))).
            ApiCallLog old = new ApiCallLog("google-places", "at-old", null, 1L, true, null, null, null, null);
            ReflectionTestUtils.setField(old, "createdAt", at);
            apiCallLogJdbcRepository.insertCopies(old, 1);
            assertThat(jdbc.queryForObject("SELECT created_at FROM api_call_logs WHERE operation = 'at-new'", Timestamp.class))
                    .as(at.toString())
                    .isEqualTo(jdbc.queryForObject("SELECT created_at FROM api_call_logs WHERE operation = 'at-old'", Timestamp.class));
        }
    }

    @Test
    void 한_문장_조회는_준비된_문장이_돼도_pgjdbc가_Sync_왕복을_먼저_하지_않는다() {
        // 시각을 형 없는 매개변수로 넘기면 pgjdbc가 문장을 설명해 두고, 결과 줄 크기를 셀 수 없는(text) 설명된 문장은 실행마다
        // Sync를 먼저 보내 응답을 기다린다 — 같은 연결에서 prepareThreshold(5)를 넘겨 여러 번 실행해 그 로그가 없는지 본다.
        List<Place> candidates = catalog("known-sync-" + UUID.randomUUID(), 3);
        List<String> googleIds = candidates.stream().map(Place::getGooglePlaceId).toList();
        User user = userWithSignals(5);
        Logger pgLogger = Logger.getLogger("org.postgresql.core.v3.QueryExecutorImpl");
        List<String> messages = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(String.valueOf(record.getMessage()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Level before = pgLogger.getLevel();
        handler.setLevel(Level.ALL);
        pgLogger.addHandler(handler);
        pgLogger.setLevel(Level.FINEST);
        try {
            for (int i = 0; i < 12; i++) {
                assertThat(candidateFacts.findKnown(user.getId(), googleIds, true,
                        new CandidateFactsJdbcRepository.CallLogRow("google-places", "sync-test", 1, LocalDateTime.now()))
                        .placesByGoogleId()).hasSize(3);
            }
        } finally {
            pgLogger.removeHandler(handler);
            pgLogger.setLevel(before);
        }
        // 로그가 실제로 잡히는지(아니면 아래 확인은 의미가 없다).
        assertThat(messages).anyMatch(m -> m.contains("FE=> Execute"));
        // 준비된(이름 있는) 문장으로 실행됐다 — 설명·Sync 문제가 생기는 조건.
        assertThat(messages).anyMatch(m -> m.contains("FE=> Bind(stmt=S_"));
        assertThat(messages).noneMatch(m -> m.contains("Forcing Sync"));
    }

    @Test
    void 요청당_SQL_지표는_빈_시간_1_2_3개에_2_3_4이다() throws Exception {
        User user = userWithSignals(10);
        List<Place> candidates = catalog("metric-" + UUID.randomUUID(), 8);
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any()))
                .thenReturn(new GooglePlacesNearbySearchResponse(candidates.stream().map(GapLatencyGuardTest::raw).toList()));
        String bearer = "Bearer " + jwt.issue(user);
        List<Double> sql = new ArrayList<>();
        for (String[] slots : List.of(new String[] {"09:00-10:00"}, new String[] {"09:00-10:00", "11:00-12:00"},
                new String[] {"09:00-10:00", "11:00-12:00", "13:00-14:00"})) {
            Trip trip = trip(user, slots);
            String uri = "/api/trips/" + trip.getId() + "/days/1/gap-recommendations";
            mvc.perform(get(uri).header("Authorization", bearer)).andReturn();
            DistributionSummary summary = meterRegistry.find("trova.db.queries.per.request")
                    .tags("uri", "/api/trips/{tripId}/days/{day}/gap-recommendations", "method", "GET").summary();
            double before = summary.totalAmount();
            assertThat(mvc.perform(get(uri).header("Authorization", bearer)).andReturn().getResponse().getStatus()).isEqualTo(200);
            sql.add(summary.totalAmount() - before);
        }
        // T82 전 6·11·16(빈 시간마다 호출 기록·카탈로그·카카오·임베딩 확인·개인화 5개). T82 4·7·10(빈 시간마다 3개).
        // T84: 빈 시간마다 묶음 문장 1개.
        assertThat(sql).containsExactly(2.0, 3.0, 4.0);
    }

    /** places 스캔 노드가 읽은 줄 수(실제 줄 × 반복)의 합. */
    private static long placesRowsRead(JsonNode node) {
        long total = 0;
        if ("places".equals(node.path("Relation Name").asText())) {
            total += node.path("Actual Rows").asLong() * node.path("Actual Loops").asLong()
                    + node.path("Rows Removed by Filter").asLong() * node.path("Actual Loops").asLong();
        }
        for (JsonNode child : node.path("Plans")) {
            total += placesRowsRead(child);
        }
        return total;
    }

    @Test
    void 개인화_SQL은_후보가_늘어도_places를_후보마다_다시_훑지_않는다() throws Exception {
        catalog("filler-" + UUID.randomUUID(), 2000);
        User user = userWithSignals(100);
        List<Long> ids = catalog("cand-" + UUID.randomUUID(), 20).stream().map(Place::getId).toList();
        jdbc.execute("ANALYZE");
        String sql = UserPreferenceSignalRepository.class.getMethod("findCandidateSimilarities", Long.class, List.class)
                .getAnnotation(Query.class).value();
        long[] read = new long[2];
        int[] counts = {5, 20};
        for (int i = 0; i < 2; i++) {
            String filled = sql.replace(":userId", String.valueOf(user.getId())).replace(":candidateIds",
                    ids.subList(0, counts[i]).stream().map(String::valueOf).collect(Collectors.joining(",")));
            String json = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) " + filled, String.class);
            read[i] = placesRowsRead(mapper.readTree(json).get(0).get("Plan"));
        }
        // 후보 15개가 늘면 후보 행 15개만 더 읽어야 한다. 고치기 전에는 안쪽에서 places를 후보마다 다시 훑어
        // (약 2,100행 × 15) 늘었다.
        assertThat(read[1] - read[0]).as("places 읽은 줄: 후보 5개 %d, 20개 %d", read[0], read[1]).isLessThanOrEqualTo(15);
    }
}

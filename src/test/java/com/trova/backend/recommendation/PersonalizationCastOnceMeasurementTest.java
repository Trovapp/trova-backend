package com.trova.backend.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.embedding.GeminiEmbeddingClient;
import com.trova.backend.embedding.GeminiTextClient;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.SignalType;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.entity.UserPreferenceSignal;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserPreferenceSignalRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 측정 전용(T79): 묶음 개인화 SQL(findCandidateSimilarities)을 고치기 전/후로 같은 방법으로 잰다. 기본 테스트 실행에서는
 * 꺼져 있고 빈 파일 build/cast-once/ENABLE이 있을 때만 돈다. 저장소에 실제로 붙은 SQL을 읽어 재므로, 같은 테스트를
 * origin/main의 저장소 파일로 돌리면 "전", 이 브랜치로 돌리면 "후"다(SQL에 MATERIALIZED가 있는지로 표시).
 * 결과는 build/cast-once/&lt;before|after&gt;-&lt;시각&gt;.json.
 *
 * - DB 안 시간: 신호 10·100·1,000 × 후보 5·20, EXPLAIN (ANALYZE, FORMAT JSON) 예열 3회 뒤 20회(중앙값·p95).
 * - API 전체: T78(GapRecommendationTimeBreakdownTest, PR #634)과 같은 조건 — pgvector 앞 toxiproxy로 DB 응답 지연 30ms,
 *   Google 근처 검색 가짜 응답 270ms 고정 지연, 신호 100개. 빈 시간 1개 후보 20개, 빈 시간 3개(후보 20개씩), 대안 장소 API(후보 20개).
 * 실제 외부 API·운영 DB는 쓰지 않는다.
 */
@EnabledIf("enabled")
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=create",
        "app.quota.place-calls-per-day=100000000",
        "logging.level.com.trova.backend.recommendation=WARN"})
@AutoConfigureMockMvc
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PersonalizationCastOnceMeasurementTest {

    static final long GOOGLE_MS = 270;
    static final long EMBED_BATCH_MS = 990;
    static final int DIMENSIONS = 768;
    static final int DB_LATENCY_MS = 30;
    static final String GAP_URI = "/api/trips/{tripId}/days/{day}/gap-recommendations";
    static final String ALT_URI = "/api/trip-places/{id}/alternatives";
    static final Path OUT = Path.of("build", "cast-once");

    static boolean enabled() {
        return Files.exists(OUT.resolve("ENABLE"));
    }

    private static final Network NETWORK = Network.newNetwork();
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.1-pg17").asCompatibleSubstituteFor("postgres"))
            .withNetwork(NETWORK).withNetworkAliases("pg");
    static final GenericContainer<?> TOXIPROXY = new GenericContainer<>(DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.9.0"))
            .withNetwork(NETWORK).withExposedPorts(8474, 8666)
            .waitingFor(Wait.forHttp("/version").forPort(8474));
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Map<String, Object> RESULT = new LinkedHashMap<>();

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) throws Exception {
        startContainers();
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://" + TOXIPROXY.getHost() + ":"
                + TOXIPROXY.getMappedPort(8666) + "/" + POSTGRES.getDatabaseName());
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    static synchronized void startContainers() throws Exception {
        if (POSTGRES.isRunning()) {
            return;
        }
        POSTGRES.start();
        TOXIPROXY.start();
        toxiproxy("POST", "/proxies", "{\"name\":\"pg\",\"listen\":\"0.0.0.0:8666\",\"upstream\":\"pg:5432\",\"enabled\":true}");
    }

    static int toxiproxy(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(java.net.URI.create(
                "http://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(8474) + path));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json");
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    static void dbLatency(int millis) throws Exception {
        toxiproxy("DELETE", "/proxies/pg/toxics/lat", null);
        if (millis > 0) {
            int status = toxiproxy("POST", "/proxies/pg/toxics", "{\"name\":\"lat\",\"type\":\"latency\",\"stream\":\"downstream\","
                    + "\"toxicity\":1.0,\"attributes\":{\"latency\":" + millis + ",\"jitter\":0}}");
            assertThat(status).isLessThan(300);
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

    private final Random random = new Random(79);
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google = i -> List.of();
    private final AtomicInteger googleCallIndex = new AtomicInteger();

    private static String repositorySql() throws NoSuchMethodException {
        return UserPreferenceSignalRepository.class
                .getMethod("findCandidateSimilarities", Long.class, List.class)
                .getAnnotation(Query.class).value();
    }

    private static String label() throws NoSuchMethodException {
        return repositorySql().contains("MATERIALIZED") ? "after" : "before";
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void stubExternal() {
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            sleep(GOOGLE_MS);
            return new GooglePlacesNearbySearchResponse(google.apply(googleCallIndex.getAndIncrement()));
        });
        when(geminiEmbeddingClient.embedBatch(any())).thenAnswer(inv -> {
            sleep(EMBED_BATCH_MS);
            List<String> texts = inv.getArgument(0);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(randomUnit());
            }
            return Optional.of(vectors);
        });
        when(geminiTextClient.generate(any())).thenReturn(Optional.empty());
    }

    // ---- 벡터·픽스처 ----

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

    private void pgvector() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768)");
    }

    private List<Place> catalog(List<String> googleIds, List<float[]> embeddings) {
        List<Place> saved = new ArrayList<>();
        for (int i = 0; i < googleIds.size(); i++) {
            String id = googleIds.get(i);
            saved.add(new Place(id, "이름-" + id, i % 2 == 0 ? "cafe" : "tourist_attraction",
                    3.0 + (i % 3) * 0.5, 10 * (i % 3 + 1), null, 37.5, 127.0, "주소-" + id));
        }
        saved = places.saveAll(saved);
        List<Object[]> args = new ArrayList<>();
        for (int i = 0; i < saved.size(); i++) {
            args.add(new Object[] {literal(embeddings.get(i)), saved.get(i).getId()});
        }
        jdbc.batchUpdate("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?", args);
        return saved;
    }

    private User userWithSignals(String name, int count, List<float[]> signalVectors) {
        User user = users.save(new User("google", "t79-" + name, name, null));
        List<String> ids = new ArrayList<>();
        List<float[]> vectors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add("sig-" + name + "-" + i);
            float[] v = randomUnit();
            vectors.add(v);
            signalVectors.add(v);
        }
        List<UserPreferenceSignal> rows = new ArrayList<>();
        for (Place place : catalog(ids, vectors)) {
            rows.add(new UserPreferenceSignal(user, place, SignalType.BOOKMARK));
        }
        signals.saveAll(rows);
        return user;
    }

    private List<Place> candidates(String prefix, int count, List<float[]> signalVectors, int offset) {
        List<String> ids = new ArrayList<>();
        List<float[]> vectors = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            ids.add(prefix + "-" + k);
            vectors.add(k % 2 == 0 ? mix(signalVectors.get((offset + k * 37) % signalVectors.size()), randomUnit()) : randomUnit());
        }
        return catalog(ids, vectors);
    }

    private static GooglePlacesNearbySearchResponse.Place raw(Place place) {
        return new GooglePlacesNearbySearchResponse.Place(place.getGooglePlaceId(),
                new GooglePlacesNearbySearchResponse.Place.DisplayName(place.getName()), List.of(place.getCategory()),
                place.getRating(), place.getUserRatingCount(), null,
                new GooglePlacesNearbySearchResponse.Place.Location(place.getLatitude(), place.getLongitude()),
                place.getAddress());
    }

    private Trip trip(User user, String... slots) {
        Trip trip = trips.save(new Trip(user, "T79", null, null));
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

    // ---- 통계 ----

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private static double percentile(List<Double> values, double p) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static String fill(String sql, Long userId, List<Long> candidateIds) {
        return sql.replace(":userId", String.valueOf(userId)).replace(":candidateIds",
                candidateIds.stream().map(String::valueOf).collect(Collectors.joining(",")));
    }

    private void write() throws Exception {
        Files.createDirectories(OUT);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        RESULT.put("label", label());
        mapper.writerWithDefaultPrettyPrinter().writeValue(OUT.resolve(label() + "-" + stamp + ".json").toFile(), RESULT);
    }

    // ---- 테스트 1: DB 안 시간 ----

    @Test
    @Order(1)
    void 묶음_개인화_SQL의_DB_안_시간을_잰다() throws Exception {
        pgvector();
        dbLatency(0);
        userWithSignals("background", 3000, new ArrayList<>());
        List<float[]> signalVectors = new ArrayList<>();
        Map<Integer, User> bySignals = new LinkedHashMap<>();
        for (int n : new int[] {10, 100, 1000}) {
            bySignals.put(n, userWithSignals("explain" + n, n, signalVectors));
        }
        List<Long> ids = candidates("explain-candidate", 20, signalVectors, 0).stream().map(Place::getId).toList();
        jdbc.execute("ANALYZE");
        String sql = repositorySql();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<Integer, User> entry : bySignals.entrySet()) {
            for (int count : new int[] {5, 20}) {
                String filled = fill(sql, entry.getValue().getId(), ids.subList(0, count));
                List<Double> execution = new ArrayList<>();
                for (int i = 0; i < 23; i++) {
                    String json = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) " + filled, String.class);
                    if (i >= 3) {
                        execution.add(mapper.readTree(json).get(0).get("Execution Time").asDouble());
                    }
                }
                // 결과 줄(후보 id + 유사도 비트)의 해시 — 전/후 실행 사이에서 같아야 한다.
                int rowsHash = jdbc.queryForList(filled).stream()
                        .map(r -> r.get("candidateid") + ":" + Double.doubleToLongBits(((Number) r.get("similarity")).doubleValue()))
                        .toList().hashCode();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("signals", entry.getKey());
                row.put("candidates", count);
                row.put("n", execution.size());
                row.put("medianMs", round(median(execution)));
                row.put("p95Ms", round(percentile(execution, 95)));
                row.put("minMs", round(Collections.min(execution)));
                row.put("maxMs", round(Collections.max(execution)));
                row.put("rowsHash", rowsHash);
                rows.add(row);
                System.out.println("T79 explain " + label() + " " + row);
            }
        }
        RESULT.put("placesRows", jdbc.queryForObject("SELECT count(*) FROM places", Long.class));
        RESULT.put("explain", rows);
        write();
    }

    // ---- 테스트 2: API 전체 ----

    record Scenario(String name, String uri, MockHttpServletRequestBuilder request,
                    IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google) {
    }

    private double sqlTotal(String uri) {
        DistributionSummary summary = meterRegistry.find("trova.db.queries.per.request")
                .tags("uri", uri, "method", "GET").summary();
        return summary == null ? 0 : summary.totalAmount();
    }

    private double[] call(Scenario scenario) throws Exception {
        googleCallIndex.set(0);
        google = scenario.google();
        double before = sqlTotal(scenario.uri());
        long start = System.nanoTime();
        MvcResult result = mvc.perform(scenario.request()).andReturn();
        double ms = (System.nanoTime() - start) / 1e6;
        assertThat(result.getResponse().getStatus()).as(scenario.name()).isEqualTo(200);
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.size()).as(scenario.name()).isPositive();
        return new double[] {ms, sqlTotal(scenario.uri()) - before};
    }

    @Test
    @Order(2)
    void 빈_시간_추천과_대안_API_전체_시간을_잰다() throws Exception {
        pgvector();
        stubExternal();
        dbLatency(0);
        List<float[]> signalVectors = new ArrayList<>();
        User user = userWithSignals("api", 100, signalVectors);
        String bearer = "Bearer " + jwt.issue(user);
        List<List<GooglePlacesNearbySearchResponse.Place>> g1 = List.of(
                candidates("g1c20", 20, signalVectors, 1).stream().map(PersonalizationCastOnceMeasurementTest::raw).toList());
        List<List<GooglePlacesNearbySearchResponse.Place>> g3 = new ArrayList<>();
        for (int g = 0; g < 3; g++) {
            g3.add(candidates("g3c20-" + g, 20, signalVectors, 7 * g + 2).stream()
                    .map(PersonalizationCastOnceMeasurementTest::raw).toList());
        }
        List<GooglePlacesNearbySearchResponse.Place> alt =
                candidates("alt", 20, signalVectors, 3).stream().map(PersonalizationCastOnceMeasurementTest::raw).toList();
        Trip oneGap = trip(user, "09:00-10:00");
        Trip threeGaps = trip(user, "09:00-10:00", "11:00-12:00", "13:00-14:00");
        Trip altTrip = trips.save(new Trip(user, "T79 대안", null, null));
        Itinerary altDay = itineraries.save(new Itinerary(altTrip, 1, null));
        Long target = tripPlaces.save(new TripPlace(altDay, "원본", "서울", "cafe",
                37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null)).getId();
        jdbc.execute("ANALYZE");

        List<Scenario> scenarios = List.of(
                new Scenario("gap1-candidates20", GAP_URI,
                        get("/api/trips/" + oneGap.getId() + "/days/1/gap-recommendations").header("Authorization", bearer),
                        i -> g1.get(0)),
                new Scenario("gap3-candidates20each", GAP_URI,
                        get("/api/trips/" + threeGaps.getId() + "/days/1/gap-recommendations").header("Authorization", bearer),
                        g3::get),
                new Scenario("alternatives-candidates20", ALT_URI,
                        get("/api/trip-places/" + target + "/alternatives").header("Authorization", bearer),
                        i -> alt));

        for (Scenario scenario : scenarios) {
            for (int i = 0; i < 10; i++) {
                call(scenario);
            }
        }
        dbLatency(DB_LATENCY_MS);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            for (int i = 0; i < 3; i++) {
                call(scenario);
            }
            List<Double> totals = new ArrayList<>();
            List<Double> sql = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                double[] sample = call(scenario);
                totals.add(sample[0]);
                sql.add(sample[1]);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scenario", scenario.name());
            row.put("dbLatencyMs", DB_LATENCY_MS);
            row.put("n", totals.size());
            row.put("meanMs", round(mean(totals)));
            row.put("p50Ms", round(median(totals)));
            row.put("p95Ms", round(percentile(totals, 95)));
            row.put("sqlPerRequest", round(mean(sql)));
            rows.add(row);
            System.out.println("T79 api " + label() + " " + row);
        }
        dbLatency(0);
        RESULT.put("fakeDelaysMs", Map.of("googleNearby", GOOGLE_MS, "geminiEmbedBatch", EMBED_BATCH_MS));
        RESULT.put("apiSignals", 100);
        RESULT.put("api", rows);
        write();
    }
}

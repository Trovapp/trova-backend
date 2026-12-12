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
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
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
 * 측정 전용(T78): 빈 시간 추천 API 한 요청의 시간이 어디에 쓰이는지 나눠 잰다. 기본 테스트 실행에서는 꺼져 있고
 * build/gap-breakdown/ENABLE 파일이 있을 때만 돈다(enabled() 참고). 결과는 build/gap-breakdown/ 아래 JSON으로 남는다.
 *
 * - DB: Testcontainers pgvector/pgvector:0.8.1-pg17 앞에 toxiproxy(2.9.0, 기존 monitoring/roundtrips와 같은 이미지)를 두고
 *   DB 응답(downstream)에 지연을 넣었다 뺀다(0ms·30ms, 운영 서버→DB 왕복 31.5ms 기록 기준).
 * - SQL 시간: DataSource를 감싸 요청 스레드의 문장 실행(execute*)과 커밋·롤백 등 연결 호출 시간을 잰다(드라이버 대기 포함).
 *   SQL 횟수는 운영 지표와 같은 trova.db.queries.per.request로도 센다.
 * - 외부 호출: Google 근처 검색·Gemini 임베딩·Gemini 텍스트는 가짜 응답에 고정 지연을 넣고 시작·끝 시각과 스레드를 남겨
 *   직렬/병렬을 본다. 실제 외부 API는 부르지 않는다.
 * - 두 번째 테스트는 묶음 개인화 SQL의 DB 안 시간을 EXPLAIN (ANALYZE, BUFFERS)로 잰다.
 */
@EnabledIf("enabled")
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=create",
        "app.quota.place-calls-per-day=100000000",
        "logging.level.com.trova.backend.recommendation=WARN"})
@AutoConfigureMockMvc
@Import(GapRecommendationTimeBreakdownTest.TimingConfig.class)
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GapRecommendationTimeBreakdownTest {

    /** 운영 기록: google-places nearby-search-alternative 평균 0.270초(docs/monitoring/2026-11-20-alternatives/prod-after.md). */
    static final long GOOGLE_MS = 270;
    /** 운영 기록: 임베딩 묶음 요청 평균 0.989초/묶음(같은 문서). */
    static final long EMBED_BATCH_MS = 990;
    /** 단건 임베딩·텍스트 생성은 이 경로에서 불리지 않는 것을 확인하려고 기록만 한다(불리면 가정값으로 지연). */
    static final long EMBED_SINGLE_MS = 400;
    static final long TEXT_MS = 1000;

    static final int DIMENSIONS = 768;
    static final String GAP_URI = "/api/trips/{tripId}/days/{day}/gap-recommendations";
    static final Path OUT = Path.of("build", "gap-breakdown");

    /**
     * 켜는 방법: 빈 파일 build/gap-breakdown/ENABLE을 만든 뒤 이 클래스만 실행한다(build/는 git에 올라가지 않아
     * 기본 ./gradlew test에서는 꺼져 있다). Gradle 테스트 JVM에 시스템 속성을 넘기려면 build.gradle을 바꿔야 해서 파일로 켠다.
     */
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

    // ---- DB 시간 계측 ----

    /** 요청 스레드에서 일어난 JDBC 호출만 센다. */
    static final class DbClock {
        static volatile Thread active;
        static long execNanos;
        static int execCount;
        static long connNanos;
        static int connCount;
        static long borrowNanos;

        static void start(Thread thread) {
            execNanos = 0;
            execCount = 0;
            connNanos = 0;
            connCount = 0;
            borrowNanos = 0;
            active = thread;
        }

        static void stop() {
            active = null;
        }

        static final Set<String> EXEC = Set.of("execute", "executeQuery", "executeUpdate", "executeBatch",
                "executeLargeUpdate", "executeLargeBatch");
        static final Set<String> CONN = Set.of("commit", "rollback", "setAutoCommit", "isValid", "setReadOnly",
                "setTransactionIsolation", "setSavepoint", "releaseSavepoint");

        @SuppressWarnings("unchecked")
        static <T> T wrap(T target, Class<T> iface) {
            return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, new Handler(target));
        }

        static final class Handler implements InvocationHandler {
            private final Object target;

            Handler(Object target) {
                this.target = target;
            }

            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                String name = method.getName();
                if (method.getDeclaringClass() == Object.class) {
                    if (name.equals("equals")) {
                        return proxy == args[0];
                    }
                    if (name.equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (name.equals("toString")) {
                        return "timed:" + target;
                    }
                }
                if (name.equals("unwrap") && args[0] instanceof Class<?> type && type.isInstance(target)) {
                    return target;
                }
                if (name.equals("isWrapperFor") && args[0] instanceof Class<?> type && type.isInstance(target)) {
                    return true;
                }
                boolean mine = Thread.currentThread() == active;
                long start = System.nanoTime();
                Object result;
                try {
                    result = method.invoke(target, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                } finally {
                    if (mine) {
                        long took = System.nanoTime() - start;
                        if (EXEC.contains(name)) {
                            execNanos += took;
                            execCount++;
                        } else if (CONN.contains(name)) {
                            connNanos += took;
                            connCount++;
                        } else if (name.equals("getConnection")) {
                            borrowNanos += took;
                        }
                    }
                }
                if (result instanceof Connection connection && name.equals("getConnection")) {
                    return wrap(connection, Connection.class);
                }
                if (result instanceof CallableStatement statement) {
                    return wrap(statement, CallableStatement.class);
                }
                if (result instanceof PreparedStatement statement) {
                    return wrap(statement, PreparedStatement.class);
                }
                if (result instanceof Statement statement && !name.equals("getStatement")) {
                    return wrap(statement, Statement.class);
                }
                return result;
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimingConfig {
        @Bean
        static BeanPostProcessor timingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource dataSource && !Proxy.isProxyClass(bean.getClass())) {
                        return DbClock.wrap(dataSource, DataSource.class);
                    }
                    return bean;
                }
            };
        }
    }

    // ---- 외부 호출 가짜 ----

    record ExternalCall(String name, long startNanos, long endNanos, String thread) {
    }

    private final List<ExternalCall> externalCalls = Collections.synchronizedList(new ArrayList<>());
    private volatile IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google = i -> List.of();
    private final AtomicInteger googleCallIndex = new AtomicInteger();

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

    private final Random random = new Random(78);
    private final ObjectMapper mapper = new ObjectMapper();

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void stubExternal() {
        when(googlePlacesApiClient.searchNearby(anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            long start = System.nanoTime();
            sleep(GOOGLE_MS);
            String type = inv.getArgument(3);
            externalCalls.add(new ExternalCall("google-nearby(" + (type == null ? "any" : type) + ")", start,
                    System.nanoTime(), Thread.currentThread().getName()));
            return new GooglePlacesNearbySearchResponse(google.apply(googleCallIndex.getAndIncrement()));
        });
        when(geminiEmbeddingClient.embedBatch(any())).thenAnswer(inv -> {
            long start = System.nanoTime();
            List<String> texts = inv.getArgument(0);
            sleep(EMBED_BATCH_MS);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(randomUnit());
            }
            externalCalls.add(new ExternalCall("gemini-embed-batch(" + texts.size() + ")", start, System.nanoTime(),
                    Thread.currentThread().getName()));
            return Optional.of(vectors);
        });
        when(geminiEmbeddingClient.embed(any())).thenAnswer(inv -> {
            long start = System.nanoTime();
            sleep(EMBED_SINGLE_MS);
            externalCalls.add(new ExternalCall("gemini-embed", start, System.nanoTime(), Thread.currentThread().getName()));
            return Optional.of(randomUnit());
        });
        when(geminiTextClient.generate(any())).thenAnswer(inv -> {
            long start = System.nanoTime();
            sleep(TEXT_MS);
            externalCalls.add(new ExternalCall("gemini-text", start, System.nanoTime(), Thread.currentThread().getName()));
            return Optional.empty();
        });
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

    /** 장소를 만들고 임베딩을 묶어서 넣는다. */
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
        User user = users.save(new User("google", "t78-" + name + "-" + System.nanoTime(), name, null));
        List<String> ids = new ArrayList<>();
        List<float[]> vectors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add("sig-" + name + "-" + i);
            float[] v = randomUnit();
            vectors.add(v);
            signalVectors.add(v);
        }
        List<Place> signalPlaces = catalog(ids, vectors);
        List<UserPreferenceSignal> rows = new ArrayList<>();
        for (Place place : signalPlaces) {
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

    private static GooglePlacesNearbySearchResponse.Place rawNew(String id, int i) {
        return new GooglePlacesNearbySearchResponse.Place(id,
                new GooglePlacesNearbySearchResponse.Place.DisplayName("이름-" + id),
                List.of(i % 2 == 0 ? "cafe" : "tourist_attraction"), 3.0 + (i % 3) * 0.5, 10 * (i % 3 + 1), null,
                new GooglePlacesNearbySearchResponse.Place.Location(37.5, 127.0), "주소-" + id);
    }

    /** 일정: 시간 쌍("HH:mm-HH:mm") 목록. */
    private Trip trip(User user, String... slots) {
        Trip trip = trips.save(new Trip(user, "T78", null, null));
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

    record Scenario(String name, String description, Trip trip, int expectedGaps,
                    IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google, boolean cold) {
    }

    private double sqlTotal() {
        DistributionSummary summary = meterRegistry.find("trova.db.queries.per.request")
                .tags("uri", GAP_URI, "method", "GET").summary();
        return summary == null ? 0 : summary.totalAmount();
    }

    private Map<String, Object> request(Scenario scenario, String bearer, int latency, int block) throws Exception {
        googleCallIndex.set(0);
        externalCalls.clear();
        google = scenario.google();
        double sqlBefore = sqlTotal();
        DbClock.start(Thread.currentThread());
        long start = System.nanoTime();
        MvcResult result = mvc.perform(get("/api/trips/" + scenario.trip().getId() + "/days/1/gap-recommendations")
                .header("Authorization", bearer)).andReturn();
        long end = System.nanoTime();
        DbClock.stop();
        assertThat(result.getResponse().getStatus()).as(scenario.name()).isEqualTo(200);
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body).as(scenario.name()).hasSize(scenario.expectedGaps());
        List<Integer> recommendations = new ArrayList<>();
        for (JsonNode gap : body) {
            recommendations.add(gap.get("recommendations").size());
        }

        List<ExternalCall> calls;
        synchronized (externalCalls) {
            calls = new ArrayList<>(externalCalls);
        }
        calls.sort((a, b) -> Long.compare(a.startNanos(), b.startNanos()));
        long externalSum = 0;
        long externalUnion = 0;
        long coveredUntil = Long.MIN_VALUE;
        List<Map<String, Object>> callRows = new ArrayList<>();
        for (ExternalCall call : calls) {
            externalSum += call.endNanos() - call.startNanos();
            long from = Math.max(call.startNanos(), coveredUntil);
            if (call.endNanos() > from) {
                externalUnion += call.endNanos() - from;
            }
            coveredUntil = Math.max(coveredUntil, call.endNanos());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", call.name());
            row.put("startMs", round((call.startNanos() - start) / 1e6));
            row.put("durMs", round((call.endNanos() - call.startNanos()) / 1e6));
            row.put("thread", call.thread());
            callRows.add(row);
        }
        double totalMs = (end - start) / 1e6;
        double sqlExecMs = DbClock.execNanos / 1e6;
        double connMs = DbClock.connNanos / 1e6;
        double externalMs = externalUnion / 1e6;
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("scenario", scenario.name());
        sample.put("dbLatencyMs", latency);
        sample.put("block", block);
        sample.put("totalMs", round(totalMs));
        sample.put("sqlPerRequestMetric", Math.round(sqlTotal() - sqlBefore));
        sample.put("jdbcExecCount", DbClock.execCount);
        sample.put("jdbcExecMs", round(sqlExecMs));
        sample.put("jdbcConnOpCount", DbClock.connCount);
        sample.put("jdbcConnOpMs", round(connMs));
        sample.put("poolBorrowMs", round(DbClock.borrowNanos / 1e6));
        sample.put("externalCount", calls.size());
        sample.put("externalSumMs", round(externalSum / 1e6));
        sample.put("externalWallMs", round(externalMs));
        sample.put("externalOverlapMs", round((externalSum - externalUnion) / 1e6));
        sample.put("otherMs", round(totalMs - sqlExecMs - connMs - externalMs));
        sample.put("recommendationsPerGap", recommendations);
        sample.put("externalCalls", callRows);
        return sample;
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private static double percentile(List<Double> sorted, double p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static double mean(List<Map<String, Object>> rows, String key) {
        return round(rows.stream().mapToDouble(r -> ((Number) r.get(key)).doubleValue()).average().orElse(0));
    }

    // ---- 테스트 1: 응답 종류별 시간 나누기 ----

    @Test
    @Order(1)
    void 응답_종류별로_전체_시간을_SQL과_외부_호출과_나머지로_나눈다() throws Exception {
        pgvector();
        stubExternal();
        dbLatency(0);
        List<float[]> signalVectors = new ArrayList<>();
        // 개인화 신호 100개(운영 분포는 모름 — 신호 수별 DB 안 시간은 테스트 2에서 10·100·1,000으로 본다).
        User user = userWithSignals("breakdown", 100, signalVectors);
        String bearer = "Bearer " + jwt.issue(user);

        // 미리 카탈로그·임베딩이 있는 후보(따뜻한 경우): 시나리오·빈 시간마다 다른 후보 묶음.
        Map<String, List<List<GooglePlacesNearbySearchResponse.Place>>> warm = new LinkedHashMap<>();
        int[][] shapes = {{1, 5}, {1, 20}, {2, 20}, {3, 20}};
        for (int[] shape : shapes) {
            List<List<GooglePlacesNearbySearchResponse.Place>> perGap = new ArrayList<>();
            for (int g = 0; g < shape[0]; g++) {
                List<String> ids = new ArrayList<>();
                List<float[]> vectors = new ArrayList<>();
                for (int k = 0; k < shape[1]; k++) {
                    ids.add("warm-g" + shape[0] + "c" + shape[1] + "-" + g + "-" + k);
                    vectors.add(k % 2 == 0 ? mix(signalVectors.get((g * 7 + k) % signalVectors.size()), randomUnit())
                            : randomUnit());
                }
                perGap.add(catalog(ids, vectors).stream().map(GapRecommendationTimeBreakdownTest::raw).toList());
            }
            warm.put("g" + shape[0] + "c" + shape[1], perGap);
        }
        AtomicInteger coldCounter = new AtomicInteger();
        List<Scenario> scenarios = List.of(
                new Scenario("none", "빈 시간 없음(19:00-20:00, 20:20-20:45)",
                        trip(user, "19:00-20:00", "20:20-20:45"), 0, i -> List.of(), false),
                new Scenario("g1c5", "빈 시간 1개(10:00~21:00, 식당 검색), 후보 5개(카탈로그·임베딩 있음)",
                        trip(user, "09:00-10:00"), 1, i -> warm.get("g1c5").get(i), false),
                new Scenario("g1c20", "빈 시간 1개, 후보 20개(카탈로그·임베딩 있음)",
                        trip(user, "09:00-10:00"), 1, i -> warm.get("g1c20").get(i), false),
                new Scenario("g2c20", "빈 시간 2개(10~11 any, 12~21 식당), 빈 시간마다 후보 20개",
                        trip(user, "09:00-10:00", "11:00-12:00"), 2, i -> warm.get("g2c20").get(i), false),
                new Scenario("g3c20", "빈 시간 3개(10~11, 12~13, 14~21), 빈 시간마다 후보 20개",
                        trip(user, "09:00-10:00", "11:00-12:00", "13:00-14:00"), 3, i -> warm.get("g3c20").get(i), false),
                new Scenario("g1c20cold", "빈 시간 1개, 처음 보는 후보 20개(카탈로그 INSERT + 임베딩 생성)",
                        trip(user, "09:00-10:00"), 1, i -> {
                            int n = coldCounter.incrementAndGet();
                            List<GooglePlacesNearbySearchResponse.Place> list = new ArrayList<>();
                            for (int k = 0; k < 20; k++) {
                                list.add(rawNew("cold-" + n + "-" + k, k));
                            }
                            return list;
                        }, true));

        // JIT·캐시 예열(지연 없음): 사용자 확인 캐시(ADR 0036)도 여기서 채운다.
        for (Scenario scenario : scenarios) {
            for (int i = 0; i < (scenario.cold() ? 5 : 20); i++) {
                request(scenario, bearer, 0, -1);
            }
        }

        int[] order = {0, 30, 30, 0};
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int block = 0; block < order.length; block++) {
            dbLatency(order[block]);
            for (Scenario scenario : scenarios) {
                for (int i = 0; i < (scenario.cold() ? 2 : 5); i++) {
                    request(scenario, bearer, order[block], block);
                }
                for (int i = 0; i < (scenario.cold() ? 8 : 15); i++) {
                    samples.add(request(scenario, bearer, order[block], block));
                }
            }
        }
        dbLatency(0);

        List<Map<String, Object>> summary = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            for (int latency : new int[] {0, 30}) {
                List<Map<String, Object>> rows = samples.stream()
                        .filter(s -> s.get("scenario").equals(scenario.name()) && ((Integer) s.get("dbLatencyMs")) == latency)
                        .toList();
                List<Double> totals = rows.stream().map(r -> ((Number) r.get("totalMs")).doubleValue()).sorted().toList();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("scenario", scenario.name());
                row.put("description", scenario.description());
                row.put("dbLatencyMs", latency);
                row.put("n", rows.size());
                row.put("meanMs", mean(rows, "totalMs"));
                row.put("p50Ms", round(median(totals)));
                row.put("p95Ms", round(percentile(totals, 95)));
                row.put("sqlPerRequestMetric", mean(rows, "sqlPerRequestMetric"));
                row.put("jdbcExecCount", mean(rows, "jdbcExecCount"));
                row.put("jdbcExecMs", mean(rows, "jdbcExecMs"));
                row.put("jdbcConnOpCount", mean(rows, "jdbcConnOpCount"));
                row.put("jdbcConnOpMs", mean(rows, "jdbcConnOpMs"));
                row.put("externalCount", mean(rows, "externalCount"));
                row.put("externalWallMs", mean(rows, "externalWallMs"));
                row.put("externalOverlapMs", mean(rows, "externalOverlapMs"));
                row.put("otherMs", mean(rows, "otherMs"));
                row.put("recommendationsPerGap", rows.isEmpty() ? List.of() : rows.get(0).get("recommendationsPerGap"));
                row.put("exampleExternalCalls", rows.isEmpty() ? List.of() : rows.get(rows.size() - 1).get("externalCalls"));
                summary.add(row);
                System.out.println("T78 breakdown " + row);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("image", "pgvector/pgvector:0.8.1-pg17 + ghcr.io/shopify/toxiproxy:2.9.0 (downstream latency)");
        out.put("fakeDelaysMs", Map.of("googleNearby", GOOGLE_MS, "geminiEmbedBatch", EMBED_BATCH_MS,
                "geminiEmbedSingle", EMBED_SINGLE_MS, "geminiText", TEXT_MS));
        out.put("userSignals", 100);
        out.put("blocks", Arrays.toString(order));
        out.put("summary", summary);
        out.put("samples", samples);
        Files.createDirectories(OUT);
        mapper.writerWithDefaultPrettyPrinter().writeValue(OUT.resolve("breakdown.json").toFile(), out);
    }

    // ---- 테스트 2: 묶음 개인화 SQL의 DB 안 시간 ----

    static final String BATCH_SQL = """
            SELECT c.id AS candidateId, top_signals.similarity AS similarity
            FROM places c
            CROSS JOIN LATERAL (
                SELECT 1 - (p.embedding <=> CAST(CAST(c.embedding AS text) AS vector)) AS similarity,
                       p.embedding <=> CAST(CAST(c.embedding AS text) AS vector) AS distance
                FROM user_preference_signals s
                JOIN places p ON s.place_id = p.id
                WHERE s.user_id = :userId AND p.embedding IS NOT NULL
                ORDER BY p.embedding <=> CAST(CAST(c.embedding AS text) AS vector)
                LIMIT 5
            ) top_signals
            WHERE c.id IN (:candidateIds) AND c.embedding IS NOT NULL
            ORDER BY c.id, top_signals.distance
            """;

    /** 후보 벡터 변환(text 왕복)을 후보마다 한 번만 하도록 고정한 비교용 변형(운영 코드 아님). */
    static final String BATCH_SQL_ONCE = """
            WITH c AS MATERIALIZED (
                SELECT id, CAST(CAST(embedding AS text) AS vector) AS ev
                FROM places WHERE id IN (:candidateIds) AND embedding IS NOT NULL
            )
            SELECT c.id AS candidateId, top_signals.similarity AS similarity
            FROM c
            CROSS JOIN LATERAL (
                SELECT 1 - (p.embedding <=> c.ev) AS similarity, p.embedding <=> c.ev AS distance
                FROM user_preference_signals s
                JOIN places p ON s.place_id = p.id
                WHERE s.user_id = :userId AND p.embedding IS NOT NULL
                ORDER BY p.embedding <=> c.ev
                LIMIT 5
            ) top_signals
            ORDER BY c.id, top_signals.distance
            """;

    static final String LEGACY_TEXT_SQL = "SELECT embedding::text FROM places WHERE id = :placeId AND embedding IS NOT NULL";

    static final String LEGACY_TOP_SQL = """
            SELECT p.name AS name, p.category AS category, p.mood AS mood,
                   1 - (p.embedding <=> CAST(:candidateEmbeddingText AS vector)) AS similarity
            FROM user_preference_signals s
            JOIN places p ON s.place_id = p.id
            WHERE s.user_id = :userId AND p.embedding IS NOT NULL
            ORDER BY p.embedding <=> CAST(:candidateEmbeddingText AS vector)
            LIMIT 5
            """;

    private static String fill(String sql, Long userId, List<Long> candidateIds) {
        return sql.replace(":userId", String.valueOf(userId)).replace(":candidateIds",
                candidateIds.stream().map(String::valueOf).collect(Collectors.joining(",")));
    }

    /** EXPLAIN ANALYZE를 예열 3회 뒤 10회 돌려 실행·계획 시간 중앙값과 마지막 버퍼 수를 돌려준다. */
    private Map<String, Object> explain(String sql) throws Exception {
        List<Double> execution = new ArrayList<>();
        List<Double> planning = new ArrayList<>();
        JsonNode last = null;
        for (int i = 0; i < 13; i++) {
            String json = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql, String.class);
            JsonNode root = mapper.readTree(json).get(0);
            if (i >= 3) {
                execution.add(root.get("Execution Time").asDouble());
                planning.add(root.get("Planning Time").asDouble());
            }
            last = root;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("executionMsMedian", round(median(execution)));
        row.put("executionMsMin", round(Collections.min(execution)));
        row.put("executionMsMax", round(Collections.max(execution)));
        row.put("planningMsMedian", round(median(planning)));
        JsonNode plan = last.get("Plan");
        row.put("sharedHitBlocks", plan.path("Shared Hit Blocks").asLong());
        row.put("sharedReadBlocks", plan.path("Shared Read Blocks").asLong());
        row.put("rows", plan.path("Actual Rows").asLong());
        return row;
    }

    private List<String> rowsOf(String sql) {
        return jdbc.queryForList(sql).stream()
                .map(r -> r.get("candidateid") + ":" + Double.doubleToLongBits(((Number) r.get("similarity")).doubleValue()))
                .toList();
    }

    @Test
    @Order(2)
    void 묶음_개인화_SQL의_DB_안_시간을_신호_수와_후보_수별로_잰다() throws Exception {
        pgvector();
        dbLatency(0);
        List<float[]> signalVectors = new ArrayList<>();
        // 다른 사용자 신호도 섞어 사용자 조건이 실제로 걸러 내게 한다.
        userWithSignals("background", 3000, new ArrayList<>());
        Map<Integer, User> bySignals = new LinkedHashMap<>();
        for (int n : new int[] {10, 100, 1000}) {
            bySignals.put(n, userWithSignals("explain" + n, n, signalVectors));
        }
        List<String> ids = new ArrayList<>();
        List<float[]> vectors = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            ids.add("explain-candidate-" + k);
            vectors.add(k % 2 == 0 ? mix(signalVectors.get(k * 37 % signalVectors.size()), randomUnit()) : randomUnit());
        }
        List<Long> candidates = catalog(ids, vectors).stream().map(Place::getId).toList();
        jdbc.execute("ANALYZE");

        List<Map<String, Object>> results = new ArrayList<>();
        Map<String, String> textPlans = new LinkedHashMap<>();
        for (boolean userIndex : new boolean[] {false, true}) {
            if (userIndex) {
                jdbc.execute("CREATE INDEX t78_signals_user ON user_preference_signals(user_id)");
                jdbc.execute("ANALYZE user_preference_signals");
            }
            for (Map.Entry<Integer, User> entry : bySignals.entrySet()) {
                Long userId = entry.getValue().getId();
                for (int count : new int[] {5, 20}) {
                    List<Long> subset = candidates.subList(0, count);
                    String batch = fill(BATCH_SQL, userId, subset);
                    String once = fill(BATCH_SQL_ONCE, userId, subset);
                    // 변형이 같은 줄을 같은 순서·같은 비트로 내는지 먼저 확인한다(시간만 비교하면 틀린 SQL이 빨라 보일 수 있다).
                    assertThat(rowsOf(once)).isEqualTo(rowsOf(batch));

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("userIdIndex", userIndex);
                    row.put("signals", entry.getKey());
                    row.put("candidates", count);
                    row.put("batch", explain(batch));
                    row.put("batchCastOnce", explain(once));
                    if (!userIndex) {
                        // 이전 경로: 후보마다 findEmbeddingText 1회 + findTopSimilarSignals 1회.
                        List<Double> textMs = new ArrayList<>();
                        List<Double> topMs = new ArrayList<>();
                        for (Long candidate : subset) {
                            String text = jdbc.queryForObject(
                                    "SELECT embedding::text FROM places WHERE id = ?", String.class, candidate);
                            textMs.add((Double) explain(LEGACY_TEXT_SQL.replace(":placeId", String.valueOf(candidate)))
                                    .get("executionMsMedian"));
                            topMs.add((Double) explain(LEGACY_TOP_SQL.replace(":userId", String.valueOf(userId))
                                    .replace(":candidateEmbeddingText", "'" + text + "'")).get("executionMsMedian"));
                        }
                        Map<String, Object> legacy = new LinkedHashMap<>();
                        legacy.put("embeddingTextMsPerCall", round(textMs.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
                        legacy.put("topSignalsMsPerCall", round(topMs.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
                        legacy.put("sumMsForAllCandidates", round(textMs.stream().mapToDouble(Double::doubleValue).sum()
                                + topMs.stream().mapToDouble(Double::doubleValue).sum()));
                        legacy.put("statements", 2 * count);
                        row.put("legacyPerCandidate", legacy);
                    }
                    results.add(row);
                    System.out.println("T78 explain " + row);
                    if (entry.getKey() == 1000 && count == 20) {
                        textPlans.put((userIndex ? "index-" : "noindex-") + "batch", String.join("\n",
                                jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS, VERBOSE) " + batch, String.class)));
                        textPlans.put((userIndex ? "index-" : "noindex-") + "batchCastOnce", String.join("\n",
                                jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS, VERBOSE) " + once, String.class)));
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("image", "pgvector/pgvector:0.8.1-pg17");
        out.put("backgroundSignals", 3000);
        out.put("method", "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON), 예열 3회 뒤 10회 중앙값");
        out.put("results", results);
        Files.createDirectories(OUT);
        mapper.writerWithDefaultPrettyPrinter().writeValue(OUT.resolve("explain.json").toFile(), out);
        for (Map.Entry<String, String> plan : textPlans.entrySet()) {
            Files.writeString(OUT.resolve("plan-" + plan.getKey() + ".txt"), plan.getValue());
        }
    }
}

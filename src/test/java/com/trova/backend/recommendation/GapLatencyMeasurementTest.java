package com.trova.backend.recommendation;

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
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.junit.jupiter.api.condition.EnabledIf;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 측정 전용(T82, T84): 빈 시간 추천·대안 장소 API 한 요청의 시간을 단계별로 나누고(JDBC 호출 하나하나의 SQL·시각, Google 대기,
 * 서비스 메서드 경계), 조건을 나쁘게 바꾼 시나리오(신호 수·카탈로그 크기·빈 시간 수·DB 지연·Google 지연·신호 없는 사용자)에서
 * 평균·p50·p95·SQL 수를 잰다. 기본 테스트 실행에서는 꺼져 있고 빈 파일 build/gap-latency/ENABLE이 있을 때만 돈다.
 * ENABLE 파일 내용(예: before·after)이 결과 파일 이름표가 된다. 결과는 build/gap-latency/&lt;이름표&gt;-&lt;시각&gt;.json.
 *
 * T79(PersonalizationCastOnceMeasurementTest)와 같은 조건: pgvector 0.8.1-pg17 앞 toxiproxy 2.9.0으로 DB 응답 지연,
 * 지연 없이 예열한 뒤 측정 지연에서 예열 3회 → 측정 40회. 실제 외부 API·운영 DB는 쓰지 않는다.
 * T84부터 Google 근처 검색 가짜 응답 지연은 고정값이 아니라 운영 분포(2026-12-11 api_call_logs: p50 83ms·p95 248ms)에 맞춘
 * 로그정규 분포에서 시나리오 이름으로 씨앗을 정해 뽑는다 — 고치기 전·후 측정이 같은 순서의 같은 지연을 받는다.
 */
@EnabledIf("enabled")
@SpringBootTest(properties = {"spring.jpa.hibernate.ddl-auto=create",
        "app.quota.place-calls-per-day=100000000",
        "logging.level.com.trova.backend.recommendation=WARN"})
@AutoConfigureMockMvc
@Import(GapLatencyMeasurementTest.TimingConfig.class)
@DirtiesContext
class GapLatencyMeasurementTest {

    static final long EMBED_BATCH_MS = 990;
    static final int DIMENSIONS = 768;
    static final String GAP_URI = "/api/trips/{tripId}/days/{day}/gap-recommendations";
    static final String ALT_URI = "/api/trip-places/{id}/alternatives";
    static final Path OUT = Path.of("build", "gap-latency");
    static final int WARM = 3;
    static final int N = 40;
    /** Google 지연 로그정규 분포: 중앙값 83ms, σ = ln(248/83)/1.645 → p95 248ms. */
    static final double GOOGLE_MEDIAN_MS = 83;
    static final double GOOGLE_SIGMA = Math.log(248.0 / 83.0) / 1.6449;

    /** 시나리오 이름으로 씨앗을 정한 Google 지연 목록(예열 + 측정 순서). scale은 느린 Google 시나리오용 배수. */
    static long[] googleDelays(String scenario, double scale, int count) {
        Random seeded = new Random(scenario.hashCode());
        long[] delays = new long[count];
        for (int i = 0; i < count; i++) {
            delays[i] = Math.round(scale * GOOGLE_MEDIAN_MS * Math.exp(GOOGLE_SIGMA * seeded.nextGaussian()));
        }
        return delays;
    }

    static boolean enabled() {
        return Files.exists(OUT.resolve("ENABLE"));
    }

    private static String label() throws Exception {
        String text = Files.readString(OUT.resolve("ENABLE")).trim();
        return text.isEmpty() ? "run" : text;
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
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(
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

    // ---- JDBC 시간선 ----

    /** 요청 하나 동안 모든 스레드의 JDBC 호출을 시각과 함께 남긴다(병렬 여부를 보려고 스레드 이름도). */
    record Event(String kind, String method, String sql, long startNanos, long endNanos, String thread) {
    }

    static final class Timeline {
        static volatile boolean recording;
        static final List<Event> EVENTS = Collections.synchronizedList(new ArrayList<>());

        static void start() {
            EVENTS.clear();
            recording = true;
        }

        static List<Event> stop() {
            recording = false;
            synchronized (EVENTS) {
                return new ArrayList<>(EVENTS);
            }
        }

        static final Set<String> EXEC = Set.of("execute", "executeQuery", "executeUpdate", "executeBatch",
                "executeLargeUpdate", "executeLargeBatch");
        static final Set<String> CONN = Set.of("commit", "rollback", "setAutoCommit", "isValid", "setReadOnly",
                "setTransactionIsolation", "setSavepoint", "releaseSavepoint", "close");

        @SuppressWarnings("unchecked")
        static <T> T wrap(T target, Class<T> iface, String sql) {
            return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, new Handler(target, sql));
        }

        static final class Handler implements InvocationHandler {
            private final Object target;
            private final String sql;

            Handler(Object target, String sql) {
                this.target = target;
                this.sql = sql;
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
                long start = System.nanoTime();
                Object result;
                try {
                    result = method.invoke(target, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                } finally {
                    if (recording) {
                        long end = System.nanoTime();
                        String thread = Thread.currentThread().getName();
                        if (EXEC.contains(name)) {
                            String text = sql != null ? sql : args != null && args.length > 0 && args[0] instanceof String s ? s : "";
                            EVENTS.add(new Event("exec", name, text, start, end, thread));
                        } else if (CONN.contains(name) && target instanceof Connection) {
                            EVENTS.add(new Event("conn", name, "", start, end, thread));
                        } else if (name.equals("getConnection")) {
                            EVENTS.add(new Event("borrow", name, "", start, end, thread));
                        }
                    }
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

    /** 서비스 메서드(빈 시간 추천·대안 장소) 바깥 호출의 시작·끝을 남긴다 — 필터·인증·직렬화와 서비스 안 계산을 나누려고. */
    static final ThreadLocal<int[]> SERVICE_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    @TestConfiguration(proxyBeanMethods = false)
    static class TimingConfig {
        @Bean
        static BeanPostProcessor timingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource dataSource && !Proxy.isProxyClass(bean.getClass())) {
                        return Timeline.wrap(dataSource, DataSource.class, null);
                    }
                    if (bean instanceof GapRecommendationService || bean instanceof AlternativeFinderService) {
                        ProxyFactory factory = new ProxyFactory(bean);
                        factory.setProxyTargetClass(true);
                        factory.addAdvice((MethodInterceptor) invocation -> {
                            int[] depth = SERVICE_DEPTH.get();
                            long start = System.nanoTime();
                            depth[0]++;
                            try {
                                return invocation.proceed();
                            } finally {
                                depth[0]--;
                                if (depth[0] == 0 && Timeline.recording) {
                                    Timeline.EVENTS.add(new Event("service", invocation.getMethod().getName(), "",
                                            start, System.nanoTime(), Thread.currentThread().getName()));
                                }
                            }
                        });
                        return factory.getProxy();
                    }
                    return bean;
                }
            };
        }
    }

    /** SQL 문장으로 단계 이름을 붙인다. */
    static String step(String sql) {
        String s = sql.toLowerCase(Locale.ROOT);
        if (s.contains("api_call_log")) {
            return "호출기록 INSERT";
        }
        if (s.contains(" from users ")) {
            return "사용자 조회";
        }
        if (s.contains("user_preference_signals")) {
            return "개인화 SQL";
        }
        if (s.contains("embedding is not null") && s.startsWith("select id")) {
            return "임베딩 있음 확인";
        }
        if (s.contains("kakao")) {
            return "카카오 분류";
        }
        if (s.contains("google_place_id") && s.contains("from places")) {
            return "카탈로그 조회";
        }
        if (s.startsWith("insert into places") || s.contains("on conflict")) {
            return "카탈로그 INSERT";
        }
        if (s.contains("trip_place") && s.contains("left join trip_members")) {
            return "대상 장소 조회(권한 포함)";
        }
        if (s.contains("trip_place") && s.contains("visit_start_time") && s.contains("exists")) {
            return "빈 시간 일정 조회";
        }
        if (s.contains("trip_place")) {
            return "여행 장소 조회";
        }
        return "기타:" + s.substring(0, Math.min(40, s.length()));
    }

    // ---- 외부 호출 가짜 ----

    record ExternalCall(long startNanos, long endNanos, String thread) {
    }

    private final List<ExternalCall> googleCalls = Collections.synchronizedList(new ArrayList<>());
    /** 이번 요청의 Google 지연(ms). 빈 시간이 여럿이면 검색마다 같은 값을 쓴다. */
    private volatile long[] googleMs = {83, 83, 83};
    private volatile IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google = i -> List.of();
    private final AtomicInteger googleCallIndex = new AtomicInteger();
    /** 한 요청 안 Google 검색 최대 수(빈 시간 3개). */
    static final int SEARCHES_PER_REQUEST = 3;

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

    private final Random random = new Random(82);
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
            int index = googleCallIndex.getAndIncrement();
            long[] delays = googleMs;
            sleep(delays[Math.min(index, delays.length - 1)]);
            List<GooglePlacesNearbySearchResponse.Place> result = google.apply(index);
            googleCalls.add(new ExternalCall(start, System.nanoTime(), Thread.currentThread().getName()));
            return new GooglePlacesNearbySearchResponse(result);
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

    // ---- 벡터·픽스처 (T79와 같은 방식) ----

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
        User user = users.save(new User("google", "t82-" + name, name, null));
        if (count == 0) {
            return user;
        }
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

    private List<GooglePlacesNearbySearchResponse.Place> candidates(String prefix, int count, List<float[]> signalVectors, int offset) {
        List<String> ids = new ArrayList<>();
        List<float[]> vectors = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            ids.add(prefix + "-" + k);
            vectors.add(k % 2 == 0 ? mix(signalVectors.get((offset + k * 37) % signalVectors.size()), randomUnit()) : randomUnit());
        }
        return catalog(ids, vectors).stream().map(GapLatencyMeasurementTest::raw).toList();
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

    private Long altTarget(User user) {
        Trip altTrip = trips.save(new Trip(user, "T82 대안", null, null));
        Itinerary altDay = itineraries.save(new Itinerary(altTrip, 1, null));
        return tripPlaces.save(new TripPlace(altDay, "원본", "서울", "cafe",
                37.5, 127.0, null, null, 1, PlaceSource.NORMAL, null)).getId();
    }

    /** 카탈로그(places)를 목표 행 수까지 임베딩 있는 장소로 채운다 — 개인화 SQL 안쪽 places 훑기의 영향을 보려고. */
    private void growCatalog(long target) {
        long current = jdbc.queryForObject("SELECT count(*) FROM places", Long.class);
        long need = target - current;
        int chunk = 2000;
        for (long done = 0; done < need; done += chunk) {
            long size = Math.min(chunk, need - done);
            jdbc.update("""
                    INSERT INTO places (google_place_id, name, category, rating, user_rating_count, latitude, longitude, address, last_synced_at, embedding)
                    SELECT 'filler-' || g, '채움-' || g, 'cafe', 4.0, 10, 37.5, 127.0, '주소', now(),
                           (SELECT CAST(array_agg(random() - 0.5) AS vector) FROM generate_series(1, 768) WHERE g > 0)
                    FROM generate_series(?, ?) g
                    """, current + done + 1, current + done + size);
        }
        jdbc.execute("ANALYZE");
    }

    // ---- 통계 ----

    private static double round(double value) {
        return Math.round(value * 10) / 10.0;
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

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    // ---- 요청 ----

    /** googleScale: Google 지연 분포 배수(1 = 운영 분포). emptyBody: 빈 시간 0개처럼 빈 목록이 정답인 시나리오. */
    record Scenario(String name, String uri, MockHttpServletRequestBuilder request,
                    IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google, int dbMs, double googleScale,
                    boolean emptyBody) {
        Scenario(String name, String uri, MockHttpServletRequestBuilder request,
                 IntFunction<List<GooglePlacesNearbySearchResponse.Place>> google, int dbMs, double googleScale) {
            this(name, uri, request, google, dbMs, googleScale, false);
        }

        Scenario withDb(int millis) {
            return new Scenario(name, uri, request, google, millis, googleScale, emptyBody);
        }
    }

    record Sample(double totalMs, double sql, String body, List<Event> events, List<ExternalCall> google, long startNanos,
                  long endNanos) {
        List<Event> jdbc() {
            return events.stream().filter(e -> !e.kind().equals("service")).toList();
        }

        Optional<Event> service() {
            return events.stream().filter(e -> e.kind().equals("service")).findFirst();
        }
    }

    private double sqlTotal(String uri) {
        DistributionSummary summary = meterRegistry.find("trova.db.queries.per.request")
                .tags("uri", uri, "method", "GET").summary();
        return summary == null ? 0 : summary.totalAmount();
    }

    private Sample call(Scenario scenario, long[] delays) throws Exception {
        googleCallIndex.set(0);
        google = scenario.google();
        googleMs = delays;
        googleCalls.clear();
        double before = sqlTotal(scenario.uri());
        Timeline.start();
        long start = System.nanoTime();
        MvcResult result = mvc.perform(scenario.request()).andReturn();
        long end = System.nanoTime();
        double ms = (end - start) / 1e6;
        List<Event> events = Timeline.stop();
        assertThat(result.getResponse().getStatus()).as(scenario.name()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (scenario.emptyBody()) {
            assertThat(mapper.readTree(body).size()).as(scenario.name()).isZero();
        } else {
            assertThat(mapper.readTree(body).size()).as(scenario.name()).isPositive();
        }
        List<ExternalCall> calls;
        synchronized (googleCalls) {
            calls = new ArrayList<>(googleCalls);
        }
        return new Sample(ms, sqlTotal(scenario.uri()) - before, body, events, calls, start, end);
    }

    /** k번째 요청(예열 포함)의 Google 검색별 지연. */
    private static long[] requestDelays(long[] all, int k) {
        long[] out = new long[SEARCHES_PER_REQUEST];
        System.arraycopy(all, k * SEARCHES_PER_REQUEST, out, 0, SEARCHES_PER_REQUEST);
        return out;
    }

    private static double ms(Event e) {
        return (e.endNanos() - e.startNanos()) / 1e6;
    }

    /**
     * 한 요청의 단계별 시간(ms). JDBC 연결 호출(커밋 등)은 바로 앞 문장의 단계에 붙인다. 서비스 경계가 잡히면 JDBC·Google을 뺀
     * 앱 시간을 서비스 전(필터·인증·컨트롤러 앞부분)·서비스 안(필터링·점수·정렬)·서비스 뒤(응답 변환·직렬화)로 나눈다.
     */
    private static Map<String, Double> steps(Sample sample) {
        Map<String, Double> out = new LinkedHashMap<>();
        String current = "연결(첫 문장 전)";
        double jdbcMs = 0;
        List<Event> sorted = new ArrayList<>(sample.jdbc());
        sorted.sort((a, b) -> Long.compare(a.startNanos(), b.startNanos()));
        for (Event e : sorted) {
            double ms = ms(e);
            jdbcMs += ms;
            if (e.kind().equals("exec")) {
                current = step(e.sql());
                out.merge(current + " (문장)", ms, Double::sum);
            } else {
                out.merge(current + " (커밋 등)", ms, Double::sum);
            }
        }
        double googleWait = sample.google().stream().mapToDouble(c -> (c.endNanos() - c.startNanos()) / 1e6).sum();
        out.put("Google 근처 검색 대기", googleWait);
        out.put("JDBC 합", jdbcMs);
        out.put("나머지(앱: 필터·인증·계산·직렬화)", sample.totalMs() - jdbcMs - googleWait);
        Optional<Event> service = sample.service();
        if (service.isPresent()) {
            Event s = service.get();
            double jdbcBefore = sorted.stream().filter(e -> e.endNanos() <= s.startNanos()).mapToDouble(GapLatencyMeasurementTest::ms).sum();
            double jdbcInside = sorted.stream().filter(e -> e.startNanos() >= s.startNanos() && e.endNanos() <= s.endNanos())
                    .mapToDouble(GapLatencyMeasurementTest::ms).sum();
            double jdbcAfter = jdbcMs - jdbcBefore - jdbcInside;
            out.put("앱: 서비스 전(필터·인증·컨트롤러, JDBC 뺌)", (s.startNanos() - sample.startNanos()) / 1e6 - jdbcBefore);
            out.put("앱: 서비스 안 계산(필터링·점수·정렬, JDBC·Google 뺌)", ms(s) - jdbcInside - googleWait);
            out.put("앱: 서비스 뒤(응답 변환·직렬화, JDBC 뺌)", (sample.endNanos() - s.endNanos()) / 1e6 - jdbcAfter);
            out.put("JDBC: 서비스 전", jdbcBefore);
        }
        return out;
    }

    private static List<Map<String, Object>> timeline(Sample sample) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Object[]> all = new ArrayList<>();
        for (Event e : sample.events()) {
            all.add(new Object[] {e.startNanos(), e.endNanos(), e.kind().equals("exec") ? step(e.sql()) : e.kind() + ":" + e.method(),
                    e.thread()});
        }
        for (ExternalCall c : sample.google()) {
            all.add(new Object[] {c.startNanos(), c.endNanos(), "Google 근처 검색", c.thread()});
        }
        all.sort((a, b) -> Long.compare((Long) a[0], (Long) b[0]));
        for (Object[] row : all) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("fromMs", round(((Long) row[0] - sample.startNanos()) / 1e6));
            r.put("toMs", round(((Long) row[1] - sample.startNanos()) / 1e6));
            r.put("what", row[2]);
            r.put("thread", row[3]);
            rows.add(r);
        }
        return rows;
    }

    private Map<String, Object> measure(Scenario scenario) throws Exception {
        dbLatency(scenario.dbMs());
        long[] delays = googleDelays(scenario.name(), scenario.googleScale(), (WARM + N) * SEARCHES_PER_REQUEST);
        for (int i = 0; i < WARM; i++) {
            call(scenario, requestDelays(delays, i));
        }
        List<Sample> samples = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            samples.add(call(scenario, requestDelays(delays, WARM + i)));
        }
        List<Double> totals = samples.stream().map(Sample::totalMs).toList();
        Map<String, Double> stepSums = new LinkedHashMap<>();
        for (Sample s : samples) {
            steps(s).forEach((k, v) -> stepSums.merge(k, v, Double::sum));
        }
        Map<String, Object> stepMeans = new LinkedHashMap<>();
        stepSums.forEach((k, v) -> stepMeans.put(k, round(v / samples.size())));
        Set<String> bodies = samples.stream().map(Sample::body).collect(Collectors.toSet());
        double med = median(totals);
        Sample typical = samples.stream().min((a, b) -> Double.compare(Math.abs(a.totalMs() - med), Math.abs(b.totalMs() - med))).orElseThrow();
        long overlapping = samples.stream().filter(s -> s.jdbc().stream()
                .anyMatch(e -> s.google().stream().anyMatch(g -> e.startNanos() < g.endNanos() && g.startNanos() < e.endNanos()))).count();
        List<Double> googleWaits = samples.stream()
                .map(s -> s.google().stream().mapToDouble(c -> (c.endNanos() - c.startNanos()) / 1e6).sum()).toList();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("scenario", scenario.name());
        row.put("dbLatencyMs", scenario.dbMs());
        row.put("googleScale", scenario.googleScale());
        row.put("googleWaitMeanMs", round(mean(googleWaits)));
        row.put("googleWaitP50Ms", round(median(googleWaits)));
        row.put("googleWaitP95Ms", round(percentile(googleWaits, 95)));
        row.put("n", samples.size());
        row.put("meanMs", round(mean(totals)));
        row.put("p50Ms", round(med));
        row.put("p95Ms", round(percentile(totals, 95)));
        row.put("minMs", round(Collections.min(totals)));
        row.put("maxMs", round(Collections.max(totals)));
        row.put("sqlPerRequest", round(mean(samples.stream().map(Sample::sql).toList())));
        row.put("jdbcCallsPerRequest", round(mean(samples.stream().map(s -> (double) s.jdbc().size()).toList())));
        row.put("dbStatementsPerRequest", round(mean(samples.stream()
                .map(s -> (double) s.jdbc().stream().filter(e -> e.kind().equals("exec")).count()).toList())));
        row.put("dbCommitsPerRequest", round(mean(samples.stream()
                .map(s -> (double) s.jdbc().stream().filter(e -> e.method().equals("commit") || e.method().equals("rollback")).count())
                .toList())));
        row.put("samplesWithDbDuringGoogle", overlapping);
        row.put("distinctBodies", bodies.size());
        row.put("bodySha256", sha256(samples.get(0).body()));
        row.put("stepsMeanMs", stepMeans);
        row.put("typicalTimeline", timeline(typical));
        System.out.println("T84 " + scenario.name() + " mean=" + row.get("meanMs") + " p50=" + row.get("p50Ms")
                + " p95=" + row.get("p95Ms") + " sql=" + row.get("sqlPerRequest") + " steps=" + stepMeans);
        return row;
    }

    private Map<String, Object> explain(Long userId, List<GooglePlacesNearbySearchResponse.Place> raw) throws Exception {
        String sql = UserPreferenceSignalRepository.class.getMethod("findCandidateSimilarities", Long.class, List.class)
                .getAnnotation(Query.class).value();
        List<Long> ids = places.findByGooglePlaceIdIn(raw.stream().map(GooglePlacesNearbySearchResponse.Place::id).toList())
                .stream().map(Place::getId).sorted().toList();
        String filled = sql.replace(":userId", String.valueOf(userId)).replace(":candidateIds",
                ids.stream().map(String::valueOf).collect(Collectors.joining(",")));
        List<Double> execution = new ArrayList<>();
        String plan = null;
        for (int i = 0; i < 13; i++) {
            String json = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) " + filled, String.class);
            if (i >= 3) {
                execution.add(mapper.readTree(json).get(0).get("Execution Time").asDouble());
            }
        }
        plan = String.join("\n", jdbc.queryForList("EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF) " + filled, String.class));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("medianMs", round(median(execution)));
        row.put("p95Ms", round(percentile(execution, 95)));
        row.put("plan", plan);
        return row;
    }

    @Test
    void 빈_시간_추천_시간_쪼개기와_시나리오별_응답_시간을_잰다() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768)");
        stubExternal();
        dbLatency(0);
        userWithSignals("background", 3000, new ArrayList<>());
        Map<Integer, User> bySignals = new LinkedHashMap<>();
        Map<Integer, List<float[]>> vectorsBySignals = new LinkedHashMap<>();
        for (int n : new int[] {10, 100, 1000}) {
            List<float[]> vectors = new ArrayList<>();
            bySignals.put(n, userWithSignals("s" + n, n, vectors));
            vectorsBySignals.put(n, vectors);
        }
        User noSignal = userWithSignals("none", 0, new ArrayList<>());
        List<float[]> base = vectorsBySignals.get(100);
        List<GooglePlacesNearbySearchResponse.Place> g1 = candidates("g1", 20, base, 1);
        List<List<GooglePlacesNearbySearchResponse.Place>> g3 = new ArrayList<>();
        for (int g = 0; g < 3; g++) {
            g3.add(candidates("g3-" + g, 20, base, 7 * g + 2));
        }
        List<GooglePlacesNearbySearchResponse.Place> alt = candidates("alt", 20, base, 3);

        Map<String, Trip> oneGap = new LinkedHashMap<>();
        Map<String, String> bearer = new LinkedHashMap<>();
        for (Map.Entry<Integer, User> e : bySignals.entrySet()) {
            oneGap.put("s" + e.getKey(), trip(e.getValue(), "09:00-10:00"));
            bearer.put("s" + e.getKey(), "Bearer " + jwt.issue(e.getValue()));
        }
        oneGap.put("none", trip(noSignal, "09:00-10:00"));
        bearer.put("none", "Bearer " + jwt.issue(noSignal));
        User u100 = bySignals.get(100);
        User u1000 = bySignals.get(1000);
        Trip threeGaps = trip(u100, "09:00-10:00", "11:00-12:00", "13:00-14:00");
        // 장소 사이 10분, 마지막 장소 뒤 하루 끝(21:00)까지 10분 — 30분 넘는 빈 시간이 없어 Google을 부르지 않는다.
        Trip noGaps = trip(u100, "09:00-10:00", "10:10-20:50");
        Long alt100 = altTarget(u100);
        Long alt1000 = altTarget(u1000);
        jdbc.execute("ANALYZE");

        IntFunction<List<GooglePlacesNearbySearchResponse.Place>> one = i -> g1;
        IntFunction<List<GooglePlacesNearbySearchResponse.Place>> three = g3::get;
        IntFunction<List<GooglePlacesNearbySearchResponse.Place>> alts = i -> alt;
        BiFunction<String, Trip, MockHttpServletRequestBuilder> gapReq = (who, trip) ->
                get("/api/trips/" + trip.getId() + "/days/1/gap-recommendations").header("Authorization", bearer.get(who));
        BiFunction<String, Long, MockHttpServletRequestBuilder> altReq = (who, id) ->
                get("/api/trip-places/" + id + "/alternatives").header("Authorization", bearer.get(who));

        List<Scenario> small = List.of(
                new Scenario("기준: 빈 시간 1·신호 100·카탈로그 4천·DB 30·Google 운영 분포", GAP_URI, gapReq.apply("s100", oneGap.get("s100")), one, 30, 1),
                new Scenario("빈 시간 0개", GAP_URI, gapReq.apply("s100", noGaps), one, 30, 1, true),
                new Scenario("빈 시간 3개", GAP_URI, gapReq.apply("s100", threeGaps), three, 30, 1),
                new Scenario("신호 10", GAP_URI, gapReq.apply("s10", oneGap.get("s10")), one, 30, 1),
                new Scenario("신호 1,000", GAP_URI, gapReq.apply("s1000", oneGap.get("s1000")), one, 30, 1),
                new Scenario("신호 없음(폴백)", GAP_URI, gapReq.apply("none", oneGap.get("none")), one, 30, 1),
                new Scenario("DB 지연 60ms", GAP_URI, gapReq.apply("s100", oneGap.get("s100")), one, 60, 1),
                new Scenario("Google 느림(분포 ×3)", GAP_URI, gapReq.apply("s100", oneGap.get("s100")), one, 30, 3),
                new Scenario("대안 장소(신호 100)", ALT_URI, altReq.apply("s100", alt100), alts, 30, 1),
                new Scenario("대안 장소(신호 1,000)", ALT_URI, altReq.apply("s1000", alt1000), alts, 30, 1),
                new Scenario("대안 장소 DB 지연 60ms", ALT_URI, altReq.apply("s100", alt100), alts, 60, 1),
                new Scenario("대안 장소 Google 느림(분포 ×3)", ALT_URI, altReq.apply("s100", alt100), alts, 30, 3));
        List<Scenario> large = List.<Scenario>of(
                new Scenario("카탈로그 4만: 기준", GAP_URI, gapReq.apply("s100", oneGap.get("s100")), one, 30, 1),
                new Scenario("카탈로그 4만: 빈 시간 3개", GAP_URI, gapReq.apply("s100", threeGaps), three, 30, 1));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("label", label());
        result.put("fakeDelaysMs", Map.of("geminiEmbedBatch", EMBED_BATCH_MS));
        result.put("googleDelay", Map.of("distribution", "lognormal", "medianMs", GOOGLE_MEDIAN_MS, "sigma", GOOGLE_SIGMA,
                "seed", "scenario name hashCode"));
        result.put("warmupPerScenario", WARM);
        result.put("nPerScenario", N);

        // 지연 없이 예열(JIT·캐시) — 모든 시나리오 10회씩.
        for (Scenario s : small) {
            Scenario fast = s.withDb(0);
            long[] delays = googleDelays("warm:" + s.name(), s.googleScale(), 10 * SEARCHES_PER_REQUEST);
            dbLatency(0);
            for (int i = 0; i < 10; i++) {
                call(fast, requestDelays(delays, i));
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        result.put("placesRowsSmall", jdbc.queryForObject("SELECT count(*) FROM places", Long.class));
        for (Scenario s : small) {
            rows.add(measure(s));
        }
        dbLatency(0);
        Map<String, Object> explain = new LinkedHashMap<>();
        explain.put("small-s100", explain(u100.getId(), g1));
        explain.put("small-s1000", explain(u1000.getId(), g1));

        growCatalog(40_000);
        // 위 사용자들의 신호 장소는 id가 작아(먼저 만든 행) 안쪽 places 훑기가 일찍 끝난다. 운영처럼 신호 장소가 카탈로그
        // 곳곳(최근 장소 포함)에 있는 경우를 보려고, 채운 뒤에 신호를 만든 사용자를 따로 둔다.
        List<float[]> lateVectors100 = new ArrayList<>();
        User late100 = userWithSignals("late100", 100, lateVectors100);
        User late1000 = userWithSignals("late1000", 1000, new ArrayList<>());
        Trip lateTrip100 = trip(late100, "09:00-10:00");
        Trip lateTrip1000 = trip(late1000, "09:00-10:00");
        bearer.put("late100", "Bearer " + jwt.issue(late100));
        bearer.put("late1000", "Bearer " + jwt.issue(late1000));
        Long altLate100 = altTarget(late100);
        jdbc.execute("ANALYZE");
        large = new ArrayList<>(large);
        large.add(new Scenario("카탈로그 4만: 신호 1,000(최근 장소)", GAP_URI, gapReq.apply("late1000", lateTrip1000), one, 30, 1));
        large.add(new Scenario("카탈로그 4만: 대안 장소(신호 100, 최근 장소)", ALT_URI, altReq.apply("late100", altLate100), alts, 30, 1));
        result.put("placesRowsLarge", jdbc.queryForObject("SELECT count(*) FROM places", Long.class));
        for (Scenario s : large) {
            dbLatency(0);
            long[] delays = googleDelays("warm:" + s.name(), s.googleScale(), 5 * SEARCHES_PER_REQUEST);
            for (int i = 0; i < 5; i++) {
                call(s.withDb(0), requestDelays(delays, i));
            }
            rows.add(measure(s));
        }
        dbLatency(0);
        explain.put("large-s100", explain(u100.getId(), g1));
        explain.put("large-s1000", explain(u1000.getId(), g1));
        explain.put("large-late100", explain(late100.getId(), g1));
        explain.put("large-late1000", explain(late1000.getId(), g1));
        result.put("scenarios", rows);
        result.put("personalizationExplain", explain);

        Files.createDirectories(OUT);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        mapper.writerWithDefaultPrettyPrinter().writeValue(OUT.resolve(label() + "-" + stamp + ".json").toFile(), result);
    }
}

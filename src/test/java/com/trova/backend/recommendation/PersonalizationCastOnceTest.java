package com.trova.backend.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trova.backend.embedding.GeminiEmbeddingClient;
import com.trova.backend.embedding.GeminiTextClient;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.SignalType;
import com.trova.backend.entity.User;
import com.trova.backend.entity.UserPreferenceSignal;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.UserPreferenceSignalRepository;
import com.trova.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 묶음 개인화 SQL(findCandidateSimilarities)이 후보 벡터의 text→vector 변환을 후보마다 한 번만 하는지 실제
 * PostgreSQL 17 + pgvector 실행 계획으로 확인한다(T79). 변환이 바깥 후보 값에 기대는 식으로 LATERAL 안에 있으면
 * PostgreSQL이 안쪽 신호 줄마다 다시 계산한다(T78 측정: 신호 1,000 × 후보 20에서 2.5초).
 * H2에는 vector 형이 없어 개인화 SQL이 실패하고 0점으로 폴백하므로 이 검사는 컨테이너에서만 의미가 있다.
 * 점수·순서가 비트까지 같은지는 PersonalizationPgvectorEquivalenceTest가 이전 후보별 경로와 비교해 지킨다.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=create")
@DirtiesContext
class PersonalizationCastOnceTest {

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
    private static final int SIGNALS = 100;
    private static final int CANDIDATES = 20;

    /** 고치기 전(#482) 묶음 SQL — 새 SQL이 같은 줄·같은 순서·같은 비트를 내는지 비교하는 기준. */
    static final String BEFORE_SQL = """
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

    @MockitoBean private GooglePlacesApiClient googlePlacesApiClient;
    @MockitoBean private GeminiEmbeddingClient geminiEmbeddingClient;
    @MockitoBean private GeminiTextClient geminiTextClient;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private PlaceRepository places;
    @Autowired private UserPreferenceSignalRepository signals;
    @Autowired private PersonalizationService personalizationService;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Random random = new Random(79);

    @BeforeEach
    void pgvector() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("ALTER TABLE places ADD COLUMN IF NOT EXISTS embedding vector(768)");
    }

    // ---- 픽스처 ----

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

    private Place place(String label, float[] embedding) {
        Place place = places.save(new Place("cast-" + label + "-" + UUID.randomUUID(), "장소-" + label, "restaurant",
                4.0, 100, null, 37.5, 127.0, "주소-" + label));
        if (embedding != null) {
            jdbc.update("UPDATE places SET embedding = CAST(? AS vector) WHERE id = ?", literal(embedding), place.getId());
        }
        return place;
    }

    private User userWithSignals(String name, int count, List<float[]> vectors) {
        User user = users.save(new User("google", "cast-" + name + "-" + UUID.randomUUID(), name, null));
        for (int i = 0; i < count; i++) {
            float[] v = randomUnit();
            vectors.add(v);
            signals.save(new UserPreferenceSignal(user, place(name + "-s" + i, v), SignalType.BOOKMARK));
        }
        return user;
    }

    /**
     * 사용자(신호 SIGNALS개) + 다른 사용자 신호(사용자 조건이 실제로 걸러 내게) + 경계 신호(0 벡터 → NaN, embedding 없음,
     * 같은 벡터 두 곳 → 거리 동점, 같은 장소 두 번) + 후보 CANDIDATES개(신호 근처·무작위·0 벡터·embedding 없음 포함).
     */
    private record Fixture(User user, User noSignals, List<Long> candidateIds) { }

    private Fixture fixture() {
        List<float[]> vectors = new ArrayList<>();
        userWithSignals("other", 200, new ArrayList<>());
        User user = userWithSignals("main", SIGNALS, vectors);
        Place zero = place("s-zero", new float[DIMENSIONS]);
        Place noEmbedding = place("s-null", null);
        Place tieA = place("tie-a", vectors.get(3));
        Place tieB = place("tie-b", vectors.get(3));
        for (Place p : List.of(zero, noEmbedding, tieA, tieB, tieA)) {
            signals.save(new UserPreferenceSignal(user, p, SignalType.GAP_INSERTED));
        }
        User noSignals = users.save(new User("google", "cast-none-" + UUID.randomUUID(), "none", null));
        List<Long> ids = new ArrayList<>();
        for (int k = 0; k < CANDIDATES - 3; k++) {
            float[] v = k % 2 == 0 ? mix(vectors.get(k * 7 % vectors.size()), randomUnit()) : randomUnit();
            ids.add(place("c" + k, v).getId());
        }
        ids.add(place("c-same", vectors.get(3)).getId());
        ids.add(place("c-zero", new float[DIMENSIONS]).getId());
        ids.add(place("c-null", null).getId());
        jdbc.execute("ANALYZE");
        return new Fixture(user, noSignals, ids);
    }

    // ---- SQL·실행 계획 ----

    /** 저장소에 실제로 붙은 SQL(고치는 대상)을 그대로 읽는다 — 복사본을 재면 고친 SQL을 확인하지 못한다. */
    private static String repositorySql() throws NoSuchMethodException {
        return UserPreferenceSignalRepository.class
                .getMethod("findCandidateSimilarities", Long.class, List.class)
                .getAnnotation(Query.class).value();
    }

    private static String fill(String sql, Long userId, List<Long> candidateIds) {
        return sql.replace(":userId", String.valueOf(userId)).replace(":candidateIds",
                candidateIds.stream().map(String::valueOf).collect(Collectors.joining(",")));
    }

    /**
     * 실행 계획 노드 중 자기 칸(Output·Sort Key·Filter 등, 자식 제외)에 후보 벡터 변환 `::text)::vector`가 보이는 노드의
     * 실제 줄 수 × 반복 수 합. 변환이 그 노드가 내보내는 줄마다 계산된다는 뜻이라, 후보마다 한 번이면 후보 수 이하다.
     * (위 노드가 같은 식을 그대로 넘겨 받는 경우에도 식이 보여 더 크게 셀 수는 있지만 작게 세지는 않는다.)
     */
    static long castEvaluations(JsonNode node) {
        ObjectNode own = node.deepCopy();
        own.remove("Plans");
        long total = own.toString().contains("::text)::vector")
                ? node.path("Actual Rows").asLong() * node.path("Actual Loops").asLong()
                : 0;
        for (JsonNode child : node.path("Plans")) {
            total += castEvaluations(child);
        }
        return total;
    }

    private List<String> rowsOf(String sql) {
        return jdbc.queryForList(sql).stream()
                .map(r -> r.get("candidateid") + ":" + Double.doubleToLongBits(((Number) r.get("similarity")).doubleValue()))
                .toList();
    }

    // ---- 테스트 ----

    @Test
    void 묶음_SQL은_후보_벡터_변환을_신호_줄마다가_아니라_후보마다_한_번만_한다() throws Exception {
        Fixture f = fixture();
        String sql = fill(repositorySql(), f.user().getId(), f.candidateIds());
        String json = jdbc.queryForObject("EXPLAIN (ANALYZE, VERBOSE, FORMAT JSON) " + sql, String.class);
        long evaluations = castEvaluations(mapper.readTree(json).get(0).get("Plan"));
        String text = String.join("\n", jdbc.queryForList("EXPLAIN (ANALYZE, VERBOSE) " + sql, String.class));
        System.out.println("T79 cast evaluations=" + evaluations + " candidates=" + CANDIDATES + "\n" + text);

        // 임베딩 있는 후보는 CANDIDATES - 1개. 0이면 검출 문자열이 계획에 없다는 뜻이라 검사 자체가 틀린 것이다.
        assertThat(evaluations)
                .as("후보 벡터 변환 계산 횟수(실행 계획 줄 수 × 반복 수)\n%s", text)
                .isBetween(1L, (long) CANDIDATES);
    }

    @Test
    void 고친_SQL은_고치기_전_SQL과_줄_순서_유사도_비트가_같다() throws Exception {
        Fixture f = fixture();
        for (User user : List.of(f.user(), f.noSignals())) {
            for (List<Long> subset : List.of(f.candidateIds(), f.candidateIds().subList(0, 5),
                    f.candidateIds().subList(CANDIDATES - 3, CANDIDATES))) {
                List<String> before = rowsOf(fill(BEFORE_SQL, user.getId(), subset));
                List<String> after = rowsOf(fill(repositorySql(), user.getId(), subset));
                assertThat(after).as("user=%s subset=%s", user.getId(), subset.size()).isEqualTo(before);
                // 저장소 메서드(Hibernate 바인딩)도 같은 줄을 낸다.
                List<String> viaRepository = signals.findCandidateSimilarities(user.getId(), subset).stream()
                        .map(r -> r.getCandidateId() + ":" + Double.doubleToLongBits(r.getSimilarity())).toList();
                assertThat(viaRepository).isEqualTo(before);
            }
        }
        // 비교가 빈 결과끼리만 맞춘 것이 아님: 신호 있는 사용자는 임베딩 있는 후보마다 5줄(0 벡터 후보는 NaN 5줄).
        assertThat(rowsOf(fill(repositorySql(), f.user().getId(), f.candidateIds()))).hasSize((CANDIDATES - 1) * 5);
        assertThat(rowsOf(fill(repositorySql(), f.noSignals().getId(), f.candidateIds()))).isEmpty();
        // 후보 0개는 SQL을 부르지 않고 빈 결과(IN ()은 SQL 오류라 서비스에서 막는다).
        assertThat(personalizationService.personalizationScores(f.user().getId(), List.of())).isEmpty();
    }
}

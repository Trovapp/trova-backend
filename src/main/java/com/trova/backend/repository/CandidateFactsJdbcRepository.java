package com.trova.backend.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.config.RequestDbQueryMetrics;
import com.trova.backend.entity.Place;
import com.trova.backend.shipandping.RequestIoTime;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.query.NativeQuery;
import org.hibernate.type.StandardBasicTypes;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 후보 장소를 고른 뒤 필요한 사실 세 가지를 DB 왕복 한 번으로 읽는다(T82): 내 저장 장소의 카카오 분류(빈 시간 추천만),
 * 임베딩이 이미 있는 후보, 후보별 개인화 top-5 유사도. 전에는 SavedPlaceRepository.findKakaoCategories,
 * PlaceRepository.findIdsWithEmbedding, UserPreferenceSignalRepository.findCandidateSimilarities를 차례로 불러 왕복이 세 번이었다.
 * 개인화 줄은 findCandidateSimilarities와 같은 SQL 조각(UserPreferenceSignalRepository 상수)으로 계산해 값·순서가 같다.
 * PostgreSQL이 아닌 DB(H2 테스트)에서는 시도하지 않고 null을 돌려준다. 실패하면 호출자가 잡아 이전 경로(따로 조회)로 돌아간다.
 */
@Repository
public class CandidateFactsJdbcRepository {

    /** 개인화 줄: 후보 id·유사도(후보 id·거리 순). */
    public record Similarity(Long candidateId, double similarity) {}

    public record CandidateFacts(
            List<SavedPlaceRepository.KakaoCategoryRow> kakaoCategories,
            Set<Long> embeddedIds,
            List<Similarity> similarities) {}

    static final String SIMILARITIES = "SELECT 2 AS kind, c.id AS candidate_id, CAST(NULL AS text) AS google_place_id, "
            + "CAST(NULL AS text) AS category, top_signals.similarity AS similarity, top_signals.distance AS distance FROM c "
            + UserPreferenceSignalRepository.TOP_SIGNALS;
    static final String EMBEDDED = "SELECT 1, c.id, NULL, NULL, NULL, NULL FROM c ";
    // findKakaoCategories(JPQL, select distinct)와 같은 조건·같은 줄 집합.
    static final String KAKAO = """
            SELECT 0, NULL, k.google_place_id, k.kakao_category_name, NULL, NULL
            FROM (SELECT DISTINCT google_place_id, kakao_category_name
                  FROM saved_places
                  WHERE user_id = :userId AND google_place_id IN (:googleIds) AND kakao_category_name IS NOT NULL) k
            """;
    static final String ORDER = "ORDER BY kind, candidate_id, distance";

    /** 구글 장소 ID로 고른 카탈로그 행과 그 후보들의 사실(T84). 카탈로그에 없는 ID는 placesByGoogleId에 없다. */
    public record KnownCandidates(Map<String, Place> placesByGoogleId, CandidateFacts facts) {}

    /** findKnown이 같은 문장에 붙여 넣는 Google 호출 기록 한 줄(성공 기록만 — 실패는 호출자가 바로 남긴다). */
    public record CallLogRow(String provider, String operation, long latencyMs, LocalDateTime createdAt) {}

    static final String KNOWN_LOG = """
            log AS (
                INSERT INTO api_call_logs
                    (provider, operation, job_id, latency_ms, success, error_message,
                     prompt_tokens, response_tokens, total_tokens, created_at)
                VALUES (:logProvider, :logOperation, NULL, :logLatency, TRUE, NULL, NULL, NULL, NULL,
                        CAST(:logCreatedAt AS timestamp))
            ),
            """;
    // c·TOP_SIGNALS는 find(…)와 같은 글자다(후보를 id 대신 구글 장소 ID로 고르는 것만 다르다 — 같은 행 집합).
    // 후보마다 top-5 유사도를 거리 순 배열로 모은다. 거리가 같은 줄은 유사도도 같아 배열 값·순서가 find의 줄과 같다.
    static final String KNOWN_VECTORS = """
            c AS MATERIALIZED (
                SELECT id, CAST(CAST(embedding AS text) AS vector) AS ev
                FROM places
                WHERE google_place_id IN (:googleIds) AND embedding IS NOT NULL
            ),
            sig AS MATERIALIZED (
            """ + UserPreferenceSignalRepository.SIGNAL_VECTORS + """
            ),
            sims AS (
                SELECT c.id, CAST(array_agg(top_signals.similarity ORDER BY top_signals.distance) AS text) AS sims
                FROM c
            """ + UserPreferenceSignalRepository.TOP_SIGNALS + """
                GROUP BY c.id
            )
            """;
    static final String KNOWN_KAKAO_JOIN = """
            LEFT JOIN (SELECT google_place_id, CAST(json_agg(DISTINCT kakao_category_name) AS text) AS kakao
                       FROM saved_places
                       WHERE user_id = :userId AND google_place_id IN (:googleIds) AND kakao_category_name IS NOT NULL
                       GROUP BY google_place_id) k ON k.google_place_id = p.google_place_id
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManagerFactory entityManagerFactory;
    // PostgreSQL(pgvector)인지 처음 한 번만 본다. 아니면(H2 테스트) 시도하지 않아 실패 SQL·경고 로그가 요청마다 생기지 않는다.
    private volatile Boolean postgres;

    public CandidateFactsJdbcRepository(NamedParameterJdbcTemplate jdbc, EntityManagerFactory entityManagerFactory) {
        this.jdbc = jdbc;
        this.entityManagerFactory = entityManagerFactory;
    }

    /**
     * Google 검색 뒤 DB 왕복을 한 번으로(T84): 호출 기록 INSERT(logRow가 있으면), 구글 장소 ID로 카탈로그 행(Place 엔티티),
     * 임베딩 유무, 후보별 개인화 top-5 유사도, 내 저장 장소의 카카오 분류(withKakao)를 한 문장으로 읽는다.
     * 전에는 호출 기록 INSERT·카탈로그 조회(PlaceCatalogService)·find(…)가 따로라 왕복이 세 번이었다.
     * 카탈로그에 없는 장소는 돌려주지 않는다 — 호출자는 빠진 장소나 좌표 복구가 필요하면 이전 경로(upsertAll·find)로 간다.
     *
     * PostgreSQL이 아니거나 바깥 트랜잭션이 있으면 null(시도하지 않음): 이 조회는 자기 연결에서 자동 커밋으로 돌기 때문에
     * 바깥 트랜잭션과 섞이면 안 된다. SQL이 실패하면 예외를 던지고 INSERT도 함께 취소된다(한 문장).
     */
    /**
     * 호출 기록 시각을 글자로 넘긴다(SQL에서 timestamp로 CAST). 시각을 Timestamp·LocalDateTime으로 넘기면 pgjdbc가 형을
     * 정하지 않고(UNSPECIFIED) 보내 서버에 문장 설명(Describe)을 받아 두는데, 설명된 문장의 결과 줄 크기를 셀 수 없으면
     * (text 칸) 실행마다 Sync를 먼저 보내고 응답을 기다려 DB 왕복이 하나 더 생긴다(pgjdbc flushIfDeadlockRisk, T84 측정).
     * 값은 이전 경로(ApiCallLogJdbcRepository의 setTimestamp)와 같게: pgjdbc처럼 마이크로초로 반올림(0.5 이상 올림)하고,
     * 시간대 없는 벽시계 시각이다(pgjdbc가 붙이던 JVM 시간대 오프셋은 timestamp 칸에서 버려지고, 세션 시간대도 JVM 시간대).
     */
    static String timestampText(LocalDateTime createdAt) {
        return createdAt.plusNanos(500).truncatedTo(ChronoUnit.MICROS).format(TIMESTAMP_TEXT);
    }

    private static final DateTimeFormatter TIMESTAMP_TEXT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");

    public KnownCandidates findKnown(Long userId, List<String> googleIds, boolean withKakao, CallLogRow logRow) {
        if (googleIds.isEmpty() || !isPostgres() || TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        String sql = "WITH " + (logRow != null ? KNOWN_LOG : "") + KNOWN_VECTORS
                + "SELECT {p.*}, p.embedding IS NOT NULL AS embedded, sims.sims AS sims, "
                + (withKakao ? "k.kakao" : "CAST(NULL AS text)") + " AS kakao "
                + "FROM places p LEFT JOIN sims ON sims.id = p.id "
                + (withKakao ? KNOWN_KAKAO_JOIN : "")
                + "WHERE p.google_place_id IN (:googleIds)";
        EntityManager em = entityManagerFactory.createEntityManager();
        List<Object[]> rows;
        try {
            @SuppressWarnings("unchecked")
            NativeQuery<Object[]> query = em.createNativeQuery(sql).unwrap(NativeQuery.class);
            query.addEntity("p", Place.class)
                    .addScalar("embedded", StandardBasicTypes.BOOLEAN)
                    .addScalar("sims", StandardBasicTypes.STRING)
                    .addScalar("kakao", StandardBasicTypes.STRING);
            query.setParameter("userId", userId);
            query.setParameterList("googleIds", googleIds);
            if (logRow != null) {
                query.setParameter("logProvider", logRow.provider());
                query.setParameter("logOperation", logRow.operation());
                query.setParameter("logLatency", logRow.latencyMs());
                query.setParameter("logCreatedAt", timestampText(logRow.createdAt()));
            }
            RequestIoTime timer = RequestIoTime.startDirectJdbc();
            try {
                rows = query.getResultList();
            } finally {
                timer.jdbcExecuteStatementEnd();
            }
        } finally {
            em.close();
        }
        Map<String, Place> places = new LinkedHashMap<>();
        List<SavedPlaceRepository.KakaoCategoryRow> kakao = new ArrayList<>();
        Set<Long> embedded = new LinkedHashSet<>();
        List<Similarity> similarities = new ArrayList<>();
        // find(…)처럼 후보 id 순으로 유사도 줄을 만든다(같은 후보 안은 거리 순).
        rows.sort(Comparator.comparing(row -> ((Place) row[0]).getId()));
        for (Object[] row : rows) {
            Place place = (Place) row[0];
            places.put(place.getGooglePlaceId(), place);
            if (Boolean.TRUE.equals(row[1])) {
                embedded.add(place.getId());
            }
            for (double similarity : parseFloat8Array((String) row[2])) {
                similarities.add(new Similarity(place.getId(), similarity));
            }
            for (String category : parseJsonStrings((String) row[3])) {
                kakao.add(new SavedPlaceRepository.KakaoCategoryRow(place.getGooglePlaceId(), category));
            }
        }
        return new KnownCandidates(places, new CandidateFacts(kakao, embedded, similarities));
    }

    /** PostgreSQL float8[]의 글자 표현("{0.1,NaN,-Infinity}")을 값으로. float8 출력은 가장 짧은 정확한 표현이라 비트가 그대로다. */
    static List<Double> parseFloat8Array(String text) {
        if (text == null || text.length() <= 2) {
            return List.of();
        }
        List<Double> values = new ArrayList<>();
        for (String part : text.substring(1, text.length() - 1).split(",")) {
            values.add(Double.parseDouble(part));
        }
        return values;
    }

    private static List<String> parseJsonStrings(String json) {
        if (json == null) {
            return List.of();
        }
        try {
            List<String> values = new ArrayList<>();
            JSON.readTree(json).forEach(node -> values.add(node.asText()));
            return values;
        } catch (Exception e) {
            throw new IllegalStateException("카카오 분류 JSON을 읽지 못했습니다", e);
        }
    }

    /**
     * candidateIds는 비어 있으면 안 된다(IN ()는 SQL 오류). googleIds가 비어 있으면 카카오 분류는 읽지 않는다.
     * PostgreSQL이 아니면 null — 호출자는 이전 경로(따로 조회)로 간다.
     */
    public CandidateFacts find(Long userId, List<Long> candidateIds, List<String> googleIds) {
        if (!isPostgres()) {
            return null;
        }
        boolean withKakao = !googleIds.isEmpty();
        String sql = "WITH " + UserPreferenceSignalRepository.CANDIDATE_AND_SIGNAL_VECTORS
                + SIMILARITIES + "UNION ALL " + EMBEDDED + (withKakao ? "UNION ALL " + KAKAO : "") + ORDER;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("candidateIds", candidateIds);
        if (withKakao) {
            params.addValue("googleIds", googleIds);
        }
        List<SavedPlaceRepository.KakaoCategoryRow> kakao = new ArrayList<>();
        Set<Long> embedded = new LinkedHashSet<>();
        List<Similarity> similarities = new ArrayList<>();
        RequestDbQueryMetrics.recordJdbcStatements(1);
        RequestIoTime timer = RequestIoTime.startDirectJdbc();
        try {
            jdbc.query(sql, params, rs -> {
                switch (rs.getInt(1)) {
                    case 0 -> kakao.add(new SavedPlaceRepository.KakaoCategoryRow(rs.getString(3), rs.getString(4)));
                    case 1 -> embedded.add(rs.getLong(2));
                    default -> similarities.add(new Similarity(rs.getLong(2), rs.getDouble(5)));
                }
            });
        } finally {
            timer.jdbcExecuteStatementEnd();
        }
        return new CandidateFacts(kakao, embedded, similarities);
    }

    private boolean isPostgres() {
        Boolean known = postgres;
        if (known == null) {
            String product = jdbc.getJdbcTemplate().execute(
                    (ConnectionCallback<String>) connection -> connection.getMetaData().getDatabaseProductName());
            known = "PostgreSQL".equals(product);
            postgres = known;
        }
        return known;
    }
}

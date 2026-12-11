package com.trova.backend.repository;

import com.trova.backend.config.RequestDbQueryMetrics;
import com.trova.backend.shipandping.RequestIoTime;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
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

    private final NamedParameterJdbcTemplate jdbc;
    // PostgreSQL(pgvector)인지 처음 한 번만 본다. 아니면(H2 테스트) 시도하지 않아 실패 SQL·경고 로그가 요청마다 생기지 않는다.
    private volatile Boolean postgres;

    public CandidateFactsJdbcRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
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

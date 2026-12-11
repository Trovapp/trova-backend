package com.trova.backend.repository;

import com.trova.backend.entity.User;
import com.trova.backend.entity.UserPreferenceSignal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface UserPreferenceSignalRepository extends JpaRepository<UserPreferenceSignal, Long> {
    void deleteByUser(User user);


    /** pgvector 코사인 유사도로 이 사용자의 과거 신호 중 후보 임베딩과 가장 비슷한 top-5를 찾는다. */
    interface SimilarSignal {
        String getName();
        String getCategory();
        String getMood();
        double getSimilarity();
    }

    @Query(value = """
            SELECT p.name AS name, p.category AS category, p.mood AS mood,
                   1 - (p.embedding <=> CAST(:candidateEmbeddingText AS vector)) AS similarity
            FROM user_preference_signals s
            JOIN places p ON s.place_id = p.id
            WHERE s.user_id = :userId AND p.embedding IS NOT NULL
            ORDER BY p.embedding <=> CAST(:candidateEmbeddingText AS vector)
            LIMIT 5
            """, nativeQuery = true)
    List<SimilarSignal> findTopSimilarSignals(
            @Param("userId") Long userId, @Param("candidateEmbeddingText") String candidateEmbeddingText);

    /** 후보 하나와 그 후보에 가장 가까운 신호 하나의 유사도(findCandidateSimilarities의 한 줄). */
    interface CandidateSimilarity {
        Long getCandidateId();
        double getSimilarity();
    }

    /**
     * 후보 벡터(c)와 사용자 신호 벡터(sig) — findCandidateSimilarities와 CandidateFactsJdbcRepository가 같은 글자를 쓴다.
     * c: 후보 벡터를 이전과 같이 text로 바꿨다가 vector로 되돌린다(findEmbeddingText → CAST(... AS vector)와 같은 값).
     * 이 변환은 후보마다 한 번만 하도록 MATERIALIZED에 둔다(T79) — LATERAL 안에서 c.embedding에 기대면 PostgreSQL이
     * 신호 줄마다 다시 계산했다(신호 1,000 × 후보 20에서 2.5초). MATERIALIZED를 빼면 CTE가 인라인돼 그 문제로 돌아간다.
     * sig: 사용자 신호 장소의 벡터를 한 번만 모은다(T82) — 전에는 후보마다 신호·places 조인을 다시 해서 places를
     * 후보 수만큼 다시 훑었다. 같은 장소의 신호가 둘이면 두 줄이다(조인과 같은 개수).
     */
    /** 사용자 신호 장소 벡터(sig의 본문) — CandidateFactsJdbcRepository가 구글 장소 ID로 후보를 고르는 묶음 조회(T84)에서도 쓴다. */
    String SIGNAL_VECTORS = """
                SELECT p.embedding
                FROM user_preference_signals s
                JOIN places p ON s.place_id = p.id
                WHERE s.user_id = :userId AND p.embedding IS NOT NULL
            """;

    String CANDIDATE_AND_SIGNAL_VECTORS = """
            c AS MATERIALIZED (
                SELECT id, CAST(CAST(embedding AS text) AS vector) AS ev
                FROM places
                WHERE id IN (:candidateIds) AND embedding IS NOT NULL
            ),
            sig AS MATERIALIZED (
            """ + SIGNAL_VECTORS + ")\n";

    /** 후보마다 가장 가까운 신호 top-5(유사도·거리). c·sig 뒤에 붙인다. */
    String TOP_SIGNALS = """
            CROSS JOIN LATERAL (
                SELECT 1 - (sig.embedding <=> c.ev) AS similarity, sig.embedding <=> c.ev AS distance
                FROM sig
                ORDER BY sig.embedding <=> c.ev
                LIMIT 5
            ) top_signals
            """;

    /**
     * findTopSimilarSignals를 후보마다 부르던 것을 한 번으로 묶는다(#482). 후보마다 같은 top-5(같은 거리 순서)를 골라
     * 후보 id·거리 순으로 돌려준다. 임베딩이 없는 후보·신호가 없는 사용자는 줄이 없다. 벡터 준비는 위 상수 주석 참고.
     */
    @Query(value = "WITH " + CANDIDATE_AND_SIGNAL_VECTORS
            + "SELECT c.id AS candidateId, top_signals.similarity AS similarity FROM c "
            + TOP_SIGNALS
            + "ORDER BY c.id, top_signals.distance", nativeQuery = true)
    List<CandidateSimilarity> findCandidateSimilarities(
            @Param("userId") Long userId, @Param("candidateIds") List<Long> candidateIds);
}

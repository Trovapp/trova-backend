package com.trova.backend.repository;

import com.trova.backend.entity.PhotoApiUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import jakarta.persistence.QueryHint;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * 사용량 한 줄을 바꾸는 문장들. 트랜잭션은 직접 부르는 쪽(UsageCounter)이 정한다: 바깥 트랜잭션과 따로, 연결을 먼저 빌린 뒤
 * 연다(ADR 0079). 여기서 REQUIRES_NEW를 쓰면 바깥 트랜잭션 안에서 연결을 하나 더 빌려, 풀이 모두 바깥에 잡히면 서로 기다린다.
 */
public interface PhotoApiUsageRepository extends JpaRepository<PhotoApiUsage, String> {

    /** 상한 안에서만 count만큼 늘린다 — 한 문장이라 동시 요청에서도 상한을 넘지 않는다. 늘렸으면 1. */
    @Modifying
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key AND used + :count <= :cap",
            nativeQuery = true)
    int reserve(@Param("key") String key, @Param("count") int count, @Param("cap") int cap);

    /** 상한 없이 늘린다. 이미 일어난 호출(파이썬 파이프라인이 남긴 기록)을 뒤에 더할 때만 쓴다. */
    @Modifying
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key", nativeQuery = true)
    int add(@Param("key") String key, @Param("count") int count);

    /** 적어도 value가 되게 올린다. 제공자가 하루 한도 소진을 알려 오면 남은 몫을 0으로 만든다. */
    @Modifying
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used, :value) WHERE usage_key = :key", nativeQuery = true)
    int raiseTo(@Param("key") String key, @Param("value") int value);

    /** 잡아 둔 몫을 돌려준다. 0 아래로는 내려가지 않는다. */
    @Modifying
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used - :count, 0) WHERE usage_key = :key", nativeQuery = true)
    int release(@Param("key") String key, @Param("count") int count);

    /** pattern(예: "chat-u:%")에 맞고 글자 순서로 before보다 앞선 줄을 지운다. 날짜가 같은 길이라 지난 날짜만 고른다. */
    @Modifying
    @Query(value = "DELETE FROM photo_api_usage WHERE usage_key LIKE :pattern AND usage_key < :before", nativeQuery = true)
    int deleteByPrefixBefore(@Param("pattern") String pattern, @Param("before") String before);

    /**
     * 지금 값을 읽는다. findById는 바깥 트랜잭션의 영속성 문맥에 먼저 읽은 엔티티가 있으면 그 값을 돌려주는데, 늘리기는 따로 커밋되므로
     * 낡은 값이 된다. 스칼라 조회는 문맥을 거치지 않는다. 바깥 트랜잭션 연결로 읽을 때 바깥의 바뀐 엔티티를 먼저 내보내지(flush)
     * 않게 한다. 내보내면 다른 줄 잠금을 기다릴 수 있는데, 그동안 UsageCounter의 키 잠금을 쥐고 있게 된다.
     */
    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query(value = "SELECT used FROM photo_api_usage WHERE usage_key = :key", nativeQuery = true)
    Optional<Integer> findUsed(@Param("key") String key);

    // 충돌 대상을 적지 않은 건 H2(테스트 DB)가 "ON CONFLICT (컬럼)"을 지원하지 않아서다(PlaceRepository와 같음).
    @Modifying
    @Query(value = "INSERT INTO photo_api_usage (usage_key, used) VALUES (:key, 0) ON CONFLICT DO NOTHING",
            nativeQuery = true)
    int insertIfAbsent(@Param("key") String key);
}

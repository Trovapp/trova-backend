package com.trova.backend.repository;

import com.trova.backend.entity.PhotoApiUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;

import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * 사용량 한 줄 바꾸기는 모두 바깥 트랜잭션과 따로 커밋한다(REQUIRES_NEW, ADR 0079). 바깥에 합류하면 서버 전체 공용 줄의 잠금을
 * 바깥이 끝날 때까지(Google·Gemini HTTP 호출과 임베딩 포함) 쥐어 다른 요청이 모두 줄을 서고, 바깥이 롤백되면 이미 보낸 요청의
 * 예약까지 사라져 상한을 넘을 수 있다. 따로 커밋하면 잠금은 UPDATE 한 문장 동안만 쥐고 새 연결도 그동안만 하나 더 쓴다.
 */
public interface PhotoApiUsageRepository extends JpaRepository<PhotoApiUsage, String> {

    /** 상한 안에서만 count만큼 늘린다 — 한 문장이라 동시 요청에서도 상한을 넘지 않는다. 늘렸으면 1. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key AND used + :count <= :cap",
            nativeQuery = true)
    int reserve(@Param("key") String key, @Param("count") int count, @Param("cap") int cap);

    /** 상한 없이 늘린다. 이미 일어난 호출(파이썬 파이프라인이 남긴 기록)을 뒤에 더할 때만 쓴다. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key", nativeQuery = true)
    int add(@Param("key") String key, @Param("count") int count);

    /** 적어도 value가 되게 올린다. 제공자가 하루 한도 소진을 알려 오면 남은 몫을 0으로 만든다. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used, :value) WHERE usage_key = :key", nativeQuery = true)
    int raiseTo(@Param("key") String key, @Param("value") int value);

    /** 잡아 둔 몫을 돌려준다. 0 아래로는 내려가지 않는다. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used - :count, 0) WHERE usage_key = :key", nativeQuery = true)
    int release(@Param("key") String key, @Param("count") int count);

    /** pattern(예: "chat-u:%")에 맞고 글자 순서로 before보다 앞선 줄을 지운다. 날짜가 같은 길이라 지난 날짜만 고른다. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "DELETE FROM photo_api_usage WHERE usage_key LIKE :pattern AND usage_key < :before", nativeQuery = true)
    int deleteByPrefixBefore(@Param("pattern") String pattern, @Param("before") String before);

    /**
     * 지금 값을 읽는다. findById는 바깥 트랜잭션의 영속성 문맥에 먼저 읽은 엔티티가 있으면 그 값을 돌려주는데, 늘리기는 따로 커밋되므로
     * 낡은 값이 된다. 스칼라 조회는 문맥을 거치지 않는다.
     */
    @Query(value = "SELECT used FROM photo_api_usage WHERE usage_key = :key", nativeQuery = true)
    Optional<Integer> findUsed(@Param("key") String key);

    // 충돌 대상을 적지 않은 건 H2(테스트 DB)가 "ON CONFLICT (컬럼)"을 지원하지 않아서다(PlaceRepository와 같음).
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "INSERT INTO photo_api_usage (usage_key, used) VALUES (:key, 0) ON CONFLICT DO NOTHING",
            nativeQuery = true)
    int insertIfAbsent(@Param("key") String key);
}

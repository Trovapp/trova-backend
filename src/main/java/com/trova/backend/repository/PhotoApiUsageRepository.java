package com.trova.backend.repository;

import com.trova.backend.entity.PhotoApiUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface PhotoApiUsageRepository extends JpaRepository<PhotoApiUsage, String> {

    /** 상한 안에서만 count만큼 늘린다 — 한 문장이라 동시 요청에서도 상한을 넘지 않는다. 늘렸으면 1. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key AND used + :count <= :cap",
            nativeQuery = true)
    int reserve(@Param("key") String key, @Param("count") int count, @Param("cap") int cap);

    /** 상한 없이 늘린다. 이미 일어난 호출(파이썬 파이프라인이 남긴 기록)을 뒤에 더할 때만 쓴다. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE photo_api_usage SET used = used + :count WHERE usage_key = :key", nativeQuery = true)
    int add(@Param("key") String key, @Param("count") int count);

    /** 적어도 value가 되게 올린다. 제공자가 하루 한도 소진을 알려 오면 남은 몫을 0으로 만든다. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used, :value) WHERE usage_key = :key", nativeQuery = true)
    int raiseTo(@Param("key") String key, @Param("value") int value);

    /** 잡아 둔 몫을 돌려준다. 0 아래로는 내려가지 않는다. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE photo_api_usage SET used = GREATEST(used - :count, 0) WHERE usage_key = :key", nativeQuery = true)
    int release(@Param("key") String key, @Param("count") int count);

    // 충돌 대상을 적지 않은 건 H2(테스트 DB)가 "ON CONFLICT (컬럼)"을 지원하지 않아서다(PlaceRepository와 같음).
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO photo_api_usage (usage_key, used) VALUES (:key, 0) ON CONFLICT DO NOTHING",
            nativeQuery = true)
    int insertIfAbsent(@Param("key") String key);
}

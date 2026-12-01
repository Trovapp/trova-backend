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

    // 충돌 대상을 적지 않은 건 H2(테스트 DB)가 "ON CONFLICT (컬럼)"을 지원하지 않아서다(PlaceRepository와 같음).
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO photo_api_usage (usage_key, used) VALUES (:key, 0) ON CONFLICT DO NOTHING",
            nativeQuery = true)
    int insertIfAbsent(@Param("key") String key);
}

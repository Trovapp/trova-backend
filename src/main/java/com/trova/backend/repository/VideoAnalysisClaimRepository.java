package com.trova.backend.repository;

import com.trova.backend.entity.VideoAnalysisClaim;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface VideoAnalysisClaimRepository extends JpaRepository<VideoAnalysisClaim, String> {

    // 맡기·대기 줄 올리기·풀기·결과 저장이 같은 행 잠금으로 차례로 돈다(ADR 0083). 트랜잭션 잠금이라 PgBouncer 트랜잭션 풀링에서도 맞다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from VideoAnalysisClaim c where c.videoKey = :key")
    Optional<VideoAnalysisClaim> findForUpdate(@Param("key") String videoKey);

    @Modifying
    @Query("update VideoAnalysisClaim c set c.leaseUntil = :until where c.videoKey = :key and c.ownerToken = :token")
    int renew(@Param("key") String videoKey, @Param("token") String token, @Param("until") LocalDateTime until);

    @Query("select c from VideoAnalysisClaim c where c.leaseUntil < :now")
    List<VideoAnalysisClaim> findExpired(@Param("now") LocalDateTime now);
}

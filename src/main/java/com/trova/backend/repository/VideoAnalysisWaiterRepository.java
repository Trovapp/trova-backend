package com.trova.backend.repository;

import com.trova.backend.entity.VideoAnalysisWaiter;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface VideoAnalysisWaiterRepository extends JpaRepository<VideoAnalysisWaiter, Long> {

    List<VideoAnalysisWaiter> findByVideoKeyOrderByParkedAtAscJobIdAsc(String videoKey);

    // 깨운 줄만 지운다 — 그 사이 다시 올라온 줄(토큰이 바뀜)은 그대로 둔다.
    @Modifying
    @Query("delete from VideoAnalysisWaiter w where w.jobId = :jobId and w.parkToken = :token")
    int deleteParked(@Param("jobId") Long jobId, @Param("token") String parkToken);

    // 대표 행이 없는데 남은 대기 줄 — 대표가 풀다가 죽었거나 깨우기가 실패한 경우.
    @Query("select w from VideoAnalysisWaiter w where w.parkedAt < :before and not exists "
            + "(select c.videoKey from VideoAnalysisClaim c where c.videoKey = w.videoKey)")
    List<VideoAnalysisWaiter> findOrphans(@Param("before") LocalDateTime before);
}

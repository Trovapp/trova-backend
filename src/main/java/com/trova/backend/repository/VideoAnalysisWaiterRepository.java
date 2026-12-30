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

    // 임대가 끝난 대표를 지울 때 그 영상의 대기 줄 시각을 새로 한다 — 끊긴 대표 작업이 다시 맡을 시간(대기 줄 기준)을 준다.
    @Modifying
    @Query("update VideoAnalysisWaiter w set w.parkedAt = :now where w.videoKey = :key")
    int touchByVideoKey(@Param("key") String videoKey, @Param("now") LocalDateTime now);

    // 대표 행이 없는데 남은 대기 줄 — 대표가 풀다가 죽었거나 깨우기가 실패한 경우.
    @Query("select w from VideoAnalysisWaiter w where w.parkedAt < :before and not exists "
            + "(select c.videoKey from VideoAnalysisClaim c where c.videoKey = w.videoKey)")
    List<VideoAnalysisWaiter> findOrphans(@Param("before") LocalDateTime before);
}

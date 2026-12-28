package com.trova.backend.repository;

import com.trova.backend.entity.VideoAnalysisResult;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

public interface VideoAnalysisResultRepository extends JpaRepository<VideoAnalysisResult, Long> {

    Optional<VideoAnalysisResult> findFirstByVideoKeyAndCreatedAtGreaterThanEqualOrderByCreatedAtDescIdDesc(
            String videoKey, LocalDateTime from);

    // 재사용 기간이 지난 결과 정리(ADR 0067) — 다시 쓰지 않으므로 표가 계속 커지지 않게 지운다.
    @Transactional
    @Modifying
    @Query("delete from VideoAnalysisResult r where r.createdAt < :before")
    int deleteCreatedBefore(@Param("before") LocalDateTime before);
}

package com.trova.backend.repository;

import com.trova.backend.entity.ServerMetricSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

public interface ServerMetricSnapshotRepository extends JpaRepository<ServerMetricSnapshot, Long> {
    List<ServerMetricSnapshot> findByInstanceNameAndMeasuredAtGreaterThanEqualOrderByMeasuredAt(String instanceName, LocalDateTime from);

    // 정리 작업(ServerMetricSnapshotRecorder.purgeOld)이 트랜잭션 없이 부른다. 사용량 줄 정리를 같은 트랜잭션에 묶지 않으려고.
    @Modifying
    @Transactional
    @Query("delete from ServerMetricSnapshot s where s.measuredAt < :before")
    int deleteOlderThan(@Param("before") LocalDateTime before);
}

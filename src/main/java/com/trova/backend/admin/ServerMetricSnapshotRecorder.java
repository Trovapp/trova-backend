package com.trova.backend.admin;

import com.trova.backend.entity.ServerMetricSnapshot;
import com.trova.backend.repository.ServerMetricSnapshotRepository;
import com.trova.backend.service.AiUsageLimits;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 5분마다 서버 상태 한 줄을 남기고, 하루 한 번 30일 지난 줄과 지난 날짜의 사용자별 AI 횟수 줄(ADR 0079)을 지운다(#161). */
@Service
public class ServerMetricSnapshotRecorder {

    private static final Logger log = LoggerFactory.getLogger(ServerMetricSnapshotRecorder.class);

    private final RequestTimingFilter timingFilter;
    private final ServerMetricSnapshotRepository repository;
    private final DataSource dataSource;
    private final String instanceName;
    // 정기 작업 스레드를 하나 같이 쓰므로 새 작업을 만들지 않고 하루 한 번 정리에 DELETE 한 문장씩만 붙인다. null이면 건너뛴다(단위 테스트).
    private final AiUsageLimits aiUsageLimits;

    public ServerMetricSnapshotRecorder(RequestTimingFilter timingFilter, ServerMetricSnapshotRepository repository,
                                        DataSource dataSource, String instanceName) {
        this(timingFilter, repository, dataSource, instanceName, null);
    }

    @Autowired
    public ServerMetricSnapshotRecorder(RequestTimingFilter timingFilter, ServerMetricSnapshotRepository repository,
                                        DataSource dataSource, @Value("${app.instance-name:local}") String instanceName,
                                        AiUsageLimits aiUsageLimits) {
        this.aiUsageLimits = aiUsageLimits;
        this.timingFilter = timingFilter;
        this.repository = repository;
        this.dataSource = dataSource;
        this.instanceName = instanceName;
    }

    // 메서드 트랜잭션을 두지 않는다 — save가 자기 트랜잭션에서 커밋돼야 실패를 여기서 잡아 표본을 되돌릴 수 있다.
    @Scheduled(fixedRate = 5, initialDelay = 5, timeUnit = TimeUnit.MINUTES)
    public void record() {
        List<RequestTimingFilter.Sample> samples = timingFilter.drain();
        List<Long> durations = samples.stream().map(RequestTimingFilter.Sample::durationMs).toList();
        Long p50 = Percentiles.of(durations, 0.5);
        Long p90 = Percentiles.of(durations, 0.9);
        int errors = (int) samples.stream().filter(s -> s.status() >= 500).count();
        Runtime rt = Runtime.getRuntime();
        int heapMb = (int) ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        try {
            repository.save(new ServerMetricSnapshot(instanceName, LocalDateTime.now(), samples.size(),
                    p50 == null ? null : p50.intValue(), p90 == null ? null : p90.intValue(), errors, heapMb, activeConnections()));
        } catch (RuntimeException e) {
            // 되돌린 표본은 다음 줄에 합쳐진다 — 그 줄의 요청 수·5xx는 실패한 구간까지 포함해 평소보다 크게 보인다(앞 칸이 비어 있으면 합쳐진 줄).
            timingFilter.restore(samples);
            throw e;
        }
    }

    @Scheduled(cron = "0 30 4 * * *")
    @Transactional
    public void purgeOld() {
        repository.deleteOlderThan(LocalDateTime.now().minusDays(30));
        if (aiUsageLimits != null) {
            try {
                // 따로 커밋한다(REQUIRES_NEW). 실패해도 위 정리는 그대로 커밋되고 다음 날 다시 지운다.
                aiUsageLimits.purgeOldUserKeys();
            } catch (RuntimeException e) {
                log.warn("지난 사용자별 AI 횟수 줄 정리 실패", e);
            }
        }
    }

    private Integer activeConnections() {
        if (dataSource instanceof HikariDataSource hikari) {
            HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
            return pool == null ? null : pool.getActiveConnections();
        }
        return null;
    }
}

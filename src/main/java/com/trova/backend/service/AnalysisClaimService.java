package com.trova.backend.service;

import com.trova.backend.entity.VideoAnalysisClaim;
import com.trova.backend.queue.ShareJobQueue;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 여러 서버에서도 같은 영상 분석은 한 번만(#718, ADR 0083). 대표와 대기 줄을 DB에 두고 임대 시간으로 죽은 대표를 푼다.
 *
 * <ul>
 *   <li>맡기: {@link AnalysisClaimStore#tryClaim} — 대표 행 잠금 안에서 대표가 되거나 대기 줄에 오른다.</li>
 *   <li>늘리기: 이 서버가 쥔 대표의 임대를 heartbeat 간격마다 lease만큼 늘린다. 살아 있으면 분석이 길어도 빼앗기지 않는다.</li>
 *   <li>울타리: 결과 저장·완료·실패 기록은 토큰이 맞을 때만. 멈췄다 돌아온 옛 서버는 새 결과를 덮거나 대표를 풀지 못한다.</li>
 *   <li>청소: 임대가 끝난 대표와 대표 없이 남은 대기 줄을 다시 대기열에 넣는다(모든 서버, 겹쳐도 한 번만).</li>
 * </ul>
 */
@Service
public class AnalysisClaimService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisClaimService.class);
    private static final int CLAIM_ATTEMPTS = 3;

    /** 맡기 결과. token은 대표일 때만 있다. */
    public record Result(AnalysisClaimStore.Kind kind, String token, Long leaderJobId, boolean joinedBefore) { }

    private final AnalysisClaimStore store;
    private final ProcessingJobLifecycleService lifecycleService;
    private final ObjectProvider<ShareJobQueue> shareJobQueue;
    private final boolean enabled;
    private final Duration lease;
    private final Duration orphanAfter;
    private final Clock clock;
    private final String serverId;
    private final Counter sweptCounter;
    // 이 서버가 지금 쥔 대표: 영상 키 → 토큰.
    private final Map<String, String> held = new ConcurrentHashMap<>();

    @Autowired
    public AnalysisClaimService(
            AnalysisClaimStore store, ProcessingJobLifecycleService lifecycleService,
            ObjectProvider<ShareJobQueue> shareJobQueue, MeterRegistry meterRegistry,
            @Value("${app.analysis-claim.enabled:true}") boolean enabled,
            @Value("${app.analysis-claim.lease-seconds:60}") long leaseSeconds,
            @Value("${app.analysis-claim.orphan-waiter-seconds:30}") long orphanSeconds
    ) {
        this(store, lifecycleService, shareJobQueue, meterRegistry, enabled, Duration.ofSeconds(leaseSeconds),
                Duration.ofSeconds(orphanSeconds), Clock.systemDefaultZone());
    }

    AnalysisClaimService(
            AnalysisClaimStore store, ProcessingJobLifecycleService lifecycleService,
            ObjectProvider<ShareJobQueue> shareJobQueue, MeterRegistry meterRegistry, boolean enabled, Duration lease,
            Duration orphanAfter, Clock clock
    ) {
        this.store = store;
        this.lifecycleService = lifecycleService;
        this.shareJobQueue = shareJobQueue;
        this.enabled = enabled;
        this.lease = lease;
        this.orphanAfter = orphanAfter;
        this.clock = clock;
        this.serverId = "jvm-" + UUID.randomUUID().toString().substring(0, 8);
        this.sweptCounter = meterRegistry.counter("trova.analysis.claim.swept");
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 대표가 되거나 대기 줄에 오른다. DB 오류는 짧게 다시 해 보고, 그래도 안 되면 예외를 던진다 — 호출자가 메모리 합류로 넘긴다.
     */
    public Result claim(String videoKey, Long jobId) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= CLAIM_ATTEMPTS; attempt++) {
            String token = UUID.randomUUID().toString();
            LocalDateTime now = LocalDateTime.now(clock);
            try {
                AnalysisClaimStore.Attempt result = store.tryClaim(videoKey, jobId, token, serverId, now, now.plus(lease));
                if (result.kind() == AnalysisClaimStore.Kind.LEADER) {
                    held.put(videoKey, token);
                    if (!result.leaderJobId().equals(jobId)) {
                        log.info("ProcessingJob {} 같은 영상 대표(작업 {})의 임대가 끝나 이어받음", jobId, result.leaderJobId());
                    }
                    return new Result(result.kind(), token, jobId, result.joinedBefore());
                }
                return new Result(result.kind(), null, result.leaderJobId(), false);
            } catch (RuntimeException e) {
                // 대표 행을 동시에 만들다 진 경우(기본 키 충돌)와 잠깐의 DB 오류. 처음부터 다시 한다.
                last = e;
                log.info("ProcessingJob {} 같은 영상 맡기 {}번째 실패: {}", jobId, attempt, e.toString());
                sleepQuietly(100L * attempt);
            }
        }
        throw last;
    }

    /**
     * 대표가 끝났을 때. 토큰이 맞을 때만 대표 행을 지우고(커밋), 대기 작업을 깨운다. terminalFailure가 있으면 같은 문구로 끝낸다.
     * 토큰이 다르면(빼앗김) 아무도 깨우지 않는다 — 새 대표가 끝날 때 깨운다.
     */
    public void release(String videoKey, Long jobId, String token, String terminalFailure) {
        held.remove(videoKey, token);
        boolean owned;
        try {
            owned = store.releaseClaim(videoKey, token);
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 같은 영상 대표 풀기 실패 — 임대가 끝나면 청소가 깨운다", jobId, e);
            return;
        }
        if (!owned) {
            log.info("ProcessingJob {} 같은 영상 대표를 이미 다른 작업이 이어받아 깨우지 않음", jobId);
            return;
        }
        wakeWaiters(videoKey, jobId, terminalFailure);
    }

    /** 토큰이 맞을 때만 work를 대표 행 잠금 트랜잭션 안에서 돌린다. 빼앗겼으면 empty. */
    public Optional<Boolean> fenced(String videoKey, String token, BooleanSupplier work) {
        return store.fenced(videoKey, token, work);
    }

    @Scheduled(fixedDelayString = "${app.analysis-claim.heartbeat-seconds:15}",
            initialDelayString = "${app.analysis-claim.heartbeat-seconds:15}", timeUnit = TimeUnit.SECONDS)
    public void heartbeat() {
        if (!enabled || held.isEmpty()) {
            return;
        }
        LocalDateTime until = LocalDateTime.now(clock).plus(lease);
        held.forEach((videoKey, token) -> {
            try {
                if (!store.renew(videoKey, token, until)) {
                    held.remove(videoKey, token);
                    log.warn("같은 영상 대표 임대를 늘리지 못함(다른 서버가 이어받음): {}", videoKey);
                }
            } catch (RuntimeException e) {
                // 다음 차례에 다시 늘린다. 그 사이 임대가 끝나면 다른 서버가 이어받고 울타리가 이 서버의 결과를 버린다.
                log.warn("같은 영상 대표 임대 늘리기 실패: {}", videoKey, e);
            }
        });
    }

    @Scheduled(fixedDelayString = "${app.analysis-claim.sweep-seconds:15}",
            initialDelayString = "${app.analysis-claim.sweep-seconds:15}", timeUnit = TimeUnit.SECONDS)
    public void sweep() {
        if (!enabled) {
            return;
        }
        try {
            sweep(LocalDateTime.now(clock));
        } catch (RuntimeException e) {
            log.warn("같은 영상 대표 청소 실패 — 다음 차례에 다시 본다", e);
        }
    }

    /** 다시 보낸 작업 수. */
    int sweep(LocalDateTime now) {
        int sent = 0;
        for (VideoAnalysisClaim claim : store.expiredClaims(now)) {
            Optional<Long> leader = store.expire(claim.getVideoKey(), claim.getOwnerToken(), now);
            if (leader.isEmpty()) {
                continue;
            }
            // 끊긴 대표 작업만 다시 보낸다 — 그 작업이 다시 맡아 분석하고 끝나면 기다리던 작업을 깨운다. 다시 맡지 못하면
            // (지워짐·정리기가 실패로 바꿈) 대표 없는 대기 줄이 되어 아래 청소가 다음 차례에 깨운다.
            log.warn("같은 영상 대표(작업 {}, {}) 임대 끝남 — 다시 보냄", leader.get(), claim.getServerId());
            if (enqueue(leader.get())) {
                sent++;
            }
        }
        for (AnalysisClaimStore.Parked parked : store.orphanWaiters(now.minus(orphanAfter))) {
            log.warn("ProcessingJob {} 대표 없이 남은 대기 줄 — 다시 보냄", parked.jobId());
            if (enqueue(parked.jobId())) {
                sent++;
                store.removeWaiter(parked);
            }
        }
        if (sent > 0) {
            sweptCounter.increment(sent);
        }
        return sent;
    }

    /**
     * 깨운 수. 대기열에 넣기만 하고 줄은 남긴다 — 깨어난 작업이 대표가 되면 자기 줄을 지우고(합류했던 표시로도 쓴다),
     * 다시 합류하면 같은 줄을 새로 쓴다. 끝난 작업의 줄은 대표가 없어진 뒤 청소가 지운다. 넣다가 죽어도 줄이 남아 청소가 다시 넣는다.
     * 결정적 실패는 같은 문구로 끝내고 줄을 지운다.
     */
    private int wakeWaiters(String videoKey, Long leaderJobId, String terminalFailure) {
        int woke = 0;
        for (AnalysisClaimStore.Parked parked : store.waitersOf(videoKey)) {
            try {
                if (terminalFailure != null) {
                    if (lifecycleService.failAnalysisIfInProgress(parked.jobId(), terminalFailure)) {
                        log.info("ProcessingJob {} 같은 영상 분석(작업 {})이 다시 해도 같은 이유로 실패 — 같은 문구로 끝냄: {}",
                                parked.jobId(), leaderJobId, terminalFailure);
                    }
                    store.removeWaiter(parked);
                } else if (!enqueue(parked.jobId())) {
                    continue;
                }
                woke++;
            } catch (RuntimeException e) {
                log.warn("ProcessingJob {} 같은 영상 대기 작업 깨우기 실패 — 청소가 다시 본다", parked.jobId(), e);
            }
        }
        return woke;
    }

    private boolean enqueue(Long jobId) {
        ShareJobQueue queue = shareJobQueue.getIfAvailable();
        if (queue == null) {
            log.warn("ProcessingJob {} 다시 넣을 대기열 없음", jobId);
            return false;
        }
        try {
            queue.enqueue(jobId);
            return true;
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 같은 영상 작업 다시 넣기 실패 — 청소·멈춘 작업 다시 보내기에 맡김", jobId, e);
            return false;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

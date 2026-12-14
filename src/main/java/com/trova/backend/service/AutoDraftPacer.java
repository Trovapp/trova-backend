package com.trova.backend.service;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.TripDraftStatus;
import com.trova.backend.queue.DraftJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.TripDraftRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * 분석 뒤 자동 일정 초안을 바로 초안 대기열에 넣지 않고 잠깐 잡아 둔다(T90, ADR 0074).
 * 영상 분석이 몰리는 동안 자동 초안의 Gemini 호출이 분석 호출과 같은 분에 겹쳐 분당 한도(429)를 넘었다.
 * 우선순위는 장소 분석 > 사용자 요청 초안 > 자동 초안이다. 그래서 자동 초안은 아래 두 조건이 맞을 때 하나씩 내보낸다.
 * 1. 대기·진행 중인 영상 분석이 없다(DB 기준, 대기열 종류와 상관없음).
 * 2. 앞서 내보낸 자동 초안이 다 만들어졌다(초안 대기열에 자동 초안이 최대 1개라 사용자 초안이 그 뒤에 길게 서지 않는다).
 * 잡아 둔 지 MAX_HOLD가 지나면 조건과 상관없이 내보낸다. 잡아 둔 초안은 메모리에만 있고 DB에는 PENDING으로 남는다.
 * 서버가 재시작되면 잡아 둔 목록은 사라지지만 StuckJobRequeueService가 PENDING 초안을 3분 뒤 다시 보낸다(기존과 같은 복구).
 * 잡고 있는 동안과 내보낸 뒤 3분 동안은 그 서비스가 이 초안을 건드리지 않는다(isHolding).
 */
@Component
public class AutoDraftPacer {

    private static final Logger log = LoggerFactory.getLogger(AutoDraftPacer.class);
    // 정리기(OrphanedJobRecoveryService, 15분)가 PENDING 초안을 실패로 바꾸기 전에 충분히 여유를 둔다.
    static final Duration MAX_HOLD = Duration.ofMinutes(5);
    // 운영 측정에서 한 번에 몰린 영상은 12개였다. 넘치면 예전처럼 그 자동 초안은 건너뛴다.
    static final int CAPACITY = 50;
    private static final List<JobStatus> ANALYSIS_OUTSTANDING = List.of(JobStatus.PENDING, JobStatus.PROCESSING);
    private static final List<TripDraftStatus> DRAFT_RUNNING = List.of(TripDraftStatus.PENDING, TripDraftStatus.PROCESSING);

    private record Held(Long draftId, Instant since) {
    }

    private final boolean enabled;
    private final ProcessingJobRepository processingJobRepository;
    private final TripDraftRepository tripDraftRepository;
    private final DraftJobQueue draftJobQueue;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    // 용량을 정한 덱이라 여러 분석 스레드가 동시에 넣어도 상한을 넘지 않는다(offerLast가 확인과 추가를 한 번에 한다).
    private final LinkedBlockingDeque<Held> held = new LinkedBlockingDeque<>(CAPACITY);
    // 방금 내보낸 초안 → 내보낸 시각. 행의 updatedAt은 만든 시각 그대로라 오래 잡아 둔 초안은 내보낸 순간 이미
    // "3분 넘은 PENDING"이다. 내보낸 뒤 PENDING_AFTER 동안은 StuckJobRequeueService가 다시 보내지 않게 한다.
    private final Map<Long, Instant> recentlyReleased = new ConcurrentHashMap<>();
    // tick은 한 스레드(스케줄러, fixedDelay)에서만 돈다. 앞서 내보낸 자동 초안.
    private volatile Long released;

    @Autowired
    public AutoDraftPacer(@Value("${app.auto-draft.pacing.enabled:true}") boolean enabled,
                          ProcessingJobRepository processingJobRepository,
                          TripDraftRepository tripDraftRepository,
                          DraftJobQueue draftJobQueue,
                          MeterRegistry meterRegistry) {
        this(enabled, processingJobRepository, tripDraftRepository, draftJobQueue, meterRegistry, Clock.systemUTC());
    }

    AutoDraftPacer(boolean enabled, ProcessingJobRepository processingJobRepository, TripDraftRepository tripDraftRepository,
                   DraftJobQueue draftJobQueue, MeterRegistry meterRegistry, Clock clock) {
        this.enabled = enabled;
        this.processingJobRepository = processingJobRepository;
        this.tripDraftRepository = tripDraftRepository;
        this.draftJobQueue = draftJobQueue;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        // Prometheus increase()가 첫 1건도 세도록 0으로 미리 만든다.
        skipped("full");
        skipped("rejected");
    }

    /**
     * 방금 저장한 자동 초안을 맡긴다. 분석 스레드에서 불리므로 DB를 읽지 않고 바로 돌아온다.
     * 잡아 둔 수가 상한이면 TaskRejectedException을 던진다. 부르는 쪽이 초안을 지운다(DraftJobQueue와 같은 약속).
     */
    public void submit(Long draftId) {
        if (!enabled) {
            draftJobQueue.enqueue(draftId);
            return;
        }
        if (!held.offerLast(new Held(draftId, clock.instant()))) {
            skipped("full").increment();
            throw new TaskRejectedException("자동 초안 대기가 가득 참");
        }
    }

    /**
     * StuckJobRequeueService가 일부러 잡아 둔 초안을 멈춘 작업으로 보고 먼저 보내지 않게 한다.
     * 내보낸 뒤 PENDING_AFTER 동안도 참이다. 내보낸 시각부터 다른 초안과 같은 3분 기준을 쓴다.
     */
    public boolean isHolding(Long draftId) {
        Instant releasedAt = recentlyReleased.get(draftId);
        if (releasedAt != null && clock.instant().isBefore(releasedAt.plus(StuckJobRequeueService.PENDING_AFTER))) {
            return true;
        }
        return held.stream().anyMatch(h -> h.draftId().equals(draftId));
    }

    /** 한 번에 최대 하나만 내보낸다. 최대 대기를 넘긴 초안이 여러 개여도 5초에 하나씩 나간다. */
    @Scheduled(fixedDelayString = "${app.auto-draft.pacing.interval-ms:5000}")
    public void tick() {
        Instant now = clock.instant();
        recentlyReleased.values().removeIf(at -> !now.isBefore(at.plus(StuckJobRequeueService.PENDING_AFTER)));
        Held head = held.peekFirst();
        if (head == null) {
            return;
        }
        Duration waited = Duration.between(head.since(), now);
        boolean timedOut = waited.compareTo(MAX_HOLD) >= 0;
        try {
            if (!timedOut && (previousStillRunning() || analysesOutstanding())) {
                return;
            }
        } catch (RuntimeException e) {
            // DB를 잠깐 못 읽어도 잡아 둔 초안은 그대로 두고 다음 차례에 다시 본다. 최대 대기가 지나면 조회 없이 나간다.
            log.warn("자동 초안 내보내기 확인 실패: {}", e.getClass().getSimpleName());
            return;
        }
        // 목록에서 빼기 전에 먼저 표시한다. StuckJobRequeueService가 후보를 읽은 뒤 거르기 전에 꺼내도 isHolding이 참이다.
        recentlyReleased.put(head.draftId(), now);
        held.pollFirst();
        release(head, waited, timedOut);
    }

    private boolean previousStillRunning() {
        Long previous = released;
        return previous != null && tripDraftRepository.findStatusById(previous).filter(DRAFT_RUNNING::contains).isPresent();
    }

    private boolean analysesOutstanding() {
        return processingJobRepository.countByAnalysisFinishedAtIsNullAndStatusIn(ANALYSIS_OUTSTANDING) > 0;
    }

    private void release(Held head, Duration waited, boolean timedOut) {
        Long draftId = head.draftId();
        try {
            draftJobQueue.enqueue(draftId);
            released = draftId;
            waitTimer(timedOut ? "timeout" : "quiet").record(waited.toMillis(), TimeUnit.MILLISECONDS);
            if (timedOut) {
                log.info("TripDraft {} 자동 초안: 분석이 계속돼 최대 대기({}분) 뒤 보냄", draftId, MAX_HOLD.toMinutes());
            }
        } catch (TaskRejectedException e) {
            recentlyReleased.remove(draftId);
            skipped("rejected").increment();
            try {
                tripDraftRepository.deleteById(draftId);
            } catch (RuntimeException deleteFailed) {
                log.warn("TripDraft {} 거절된 자동 초안 삭제 실패", draftId, deleteFailed);
            }
            log.warn("TripDraft {} 자동 초안 대기열이 가득 차 건너뜀", draftId);
        } catch (RuntimeException e) {
            // 대기열에 들어가지 않았으니 표시를 지운다. 행은 PENDING으로 남아 StuckJobRequeueService가 다음 차례에 다시 보낸다.
            recentlyReleased.remove(draftId);
            log.error("TripDraft {} 자동 초안 보내기 실패", draftId, e);
        }
    }

    private Timer waitTimer(String result) {
        return Timer.builder("trova.auto_draft.wait")
                .description("분석 뒤 자동 일정 초안을 초안 대기열에 넣기 전까지 잡아 둔 시간")
                .tag("result", result)
                .register(meterRegistry);
    }

    private Counter skipped(String reason) {
        return Counter.builder("trova.auto_draft.skipped")
                .description("대기가 가득 차거나 초안 대기열이 거절해 만들지 않은 자동 일정 초안 수")
                .tag("reason", reason)
                .register(meterRegistry);
    }
}

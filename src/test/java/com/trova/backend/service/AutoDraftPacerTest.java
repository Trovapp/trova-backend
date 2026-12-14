package com.trova.backend.service;

import com.trova.backend.entity.TripDraftStatus;
import com.trova.backend.queue.DraftJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.TripDraftRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 분석이 몰릴 때 자동 초안이 분석과 같은 분에 Gemini를 부르지 않게 줄 세운다(T90).
 * 가짜 초안 대기열은 받은 초안을 "만드는 중"으로 두고, 동시에 만드는 자동 초안 수의 최댓값을 센다(=동시 Gemini 호출 묶음 수).
 */
class AutoDraftPacerTest {

    private final ProcessingJobRepository jobs = mock(ProcessingJobRepository.class);
    private final TripDraftRepository drafts = mock(TripDraftRepository.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final FakeDraftQueue queue = new FakeDraftQueue();
    private final MutableClock clock = new MutableClock();
    private AutoDraftPacer pacer;

    @BeforeEach
    void setUp() {
        when(drafts.findStatusById(anyLong())).thenAnswer(inv -> queue.status(inv.getArgument(0)));
        analysesOutstanding(0);
        pacer = new AutoDraftPacer(true, jobs, drafts, queue, meterRegistry, clock);
    }

    private void analysesOutstanding(long count) {
        when(jobs.countByAnalysisFinishedAtIsNullAndStatusIn(anyList())).thenReturn(count);
    }

    @Test
    void 분석이_진행_중이면_자동_초안을_내보내지_않고_잡아_둔다() {
        analysesOutstanding(2);

        pacer.submit(10L);
        pacer.tick();

        assertThat(queue.received).isEmpty();
        assertThat(pacer.isHolding(10L)).isTrue();
    }

    @Test
    void 분석이_끝나면_내보내고_잡아_둔_시간을_기록한다() {
        analysesOutstanding(1);
        pacer.submit(10L);
        pacer.tick();
        clock.advance(Duration.ofSeconds(40));

        analysesOutstanding(0);
        pacer.tick();

        assertThat(queue.received).containsExactly(10L);
        assertThat(meterRegistry.get("trova.auto_draft.wait").tag("result", "quiet").timer().totalTime(TimeUnit.SECONDS))
                .isEqualTo(40.0);
    }

    @Test
    void 자동_초안이_몰려도_한_번에_하나씩만_만든다() {
        for (long id = 1; id <= 5; id++) {
            pacer.submit(id);
        }

        for (int i = 0; i < 3; i++) {
            pacer.tick();
        }
        assertThat(queue.received).containsExactly(1L);

        queue.finish(1L);
        pacer.tick();
        pacer.tick();
        assertThat(queue.received).containsExactly(1L, 2L);

        for (long id = 2; id <= 5; id++) {
            queue.finish(id);
            pacer.tick();
        }
        assertThat(queue.received).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(queue.maxRunning).isEqualTo(1);
    }

    @Test
    void 여러_스레드가_동시에_넣어도_모두_한_번씩_하나씩_나간다() throws Exception {
        int count = 20;
        ExecutorService threads = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (long id = 1; id <= count; id++) {
                long draftId = id;
                threads.submit(() -> {
                    start.await();
                    pacer.submit(draftId);
                    return null;
                });
            }
            start.countDown();
        } finally {
            threads.shutdown();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        for (int i = 0; i < count * 2; i++) {
            pacer.tick();
            queue.finishAll();
        }

        assertThat(queue.received).hasSize(count).doesNotHaveDuplicates();
        assertThat(queue.maxRunning).isEqualTo(1);
    }

    @Test
    void 최대_대기를_넘기면_분석_중이어도_내보낸다() {
        analysesOutstanding(3);
        pacer.submit(10L);
        clock.advance(AutoDraftPacer.MAX_HOLD);

        pacer.tick();

        assertThat(queue.received).containsExactly(10L);
        assertThat(meterRegistry.get("trova.auto_draft.wait").tag("result", "timeout").timer().count()).isEqualTo(1);
    }

    @Test
    void 오래_잡아_둔_뒤_내보낸_초안은_3분_동안_멈춘_작업으로_다시_보내지_않게_한다() {
        // 행의 updatedAt은 만든 시각 그대로라 내보낸 순간 이미 3분 넘은 PENDING이다(T90 검증 지적).
        analysesOutstanding(3);
        pacer.submit(10L);
        clock.advance(AutoDraftPacer.MAX_HOLD);
        pacer.tick();
        assertThat(queue.received).containsExactly(10L);

        clock.advance(StuckJobRequeueService.PENDING_AFTER.minusSeconds(1));
        assertThat(pacer.isHolding(10L)).isTrue();

        clock.advance(Duration.ofSeconds(1));
        assertThat(pacer.isHolding(10L)).isFalse();
    }

    @Test
    void 대기열에_넣는_순간에도_다시_보내기_대상에서_빠져_있다() {
        // StuckJobRequeueService가 후보를 읽은 뒤 거르기 전에 tick이 꺼내도 두 쪽이 다 보내지 않게 한다.
        queue.onEnqueue = id -> assertThat(pacer.isHolding(id)).isTrue();
        pacer.submit(10L);

        pacer.tick();

        assertThat(queue.received).containsExactly(10L);
    }

    @Test
    void 보내기에_실패한_초안은_바로_다시_보내기_대상이_된다() {
        queue.fail = true;
        pacer.submit(10L);

        pacer.tick();

        assertThat(pacer.isHolding(10L)).isFalse();
    }

    @Test
    void 여러_스레드가_동시에_넣어도_상한을_넘지_않는다() throws Exception {
        analysesOutstanding(1);
        int threadsCount = 8;
        int perThread = 20;
        ExecutorService threads = Executors.newFixedThreadPool(threadsCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Long> accepted = Collections.synchronizedList(new ArrayList<>());
        try {
            for (int t = 0; t < threadsCount; t++) {
                long base = t * 1000L;
                threads.submit(() -> {
                    start.await();
                    for (long i = 0; i < perThread; i++) {
                        try {
                            pacer.submit(base + i);
                            accepted.add(base + i);
                        } catch (TaskRejectedException ignored) {
                            // 상한을 넘은 것은 거절된다.
                        }
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            threads.shutdown();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(accepted).hasSize(AutoDraftPacer.CAPACITY);
    }

    @Test
    void 잡아_둔_수가_상한이면_거절하고_건너뜀을_센다() {
        analysesOutstanding(1);
        for (long id = 1; id <= AutoDraftPacer.CAPACITY; id++) {
            pacer.submit(id);
        }

        assertThatThrownBy(() -> pacer.submit(999L)).isInstanceOf(TaskRejectedException.class);
        assertThat(pacer.isHolding(999L)).isFalse();
        assertThat(meterRegistry.get("trova.auto_draft.skipped").tag("reason", "full").counter().count()).isEqualTo(1);
    }

    @Test
    void 초안_대기열이_거절하면_초안을_지우고_건너뜀을_센다() {
        queue.reject = true;
        pacer.submit(10L);

        pacer.tick();

        verify(drafts).deleteById(10L);
        assertThat(pacer.isHolding(10L)).isFalse();
        assertThat(meterRegistry.get("trova.auto_draft.skipped").tag("reason", "rejected").counter().count()).isEqualTo(1);
    }

    @Test
    void 상태_조회가_실패하면_다음_차례까지_그대로_잡아_둔다() {
        when(jobs.countByAnalysisFinishedAtIsNullAndStatusIn(anyList())).thenThrow(new IllegalStateException("db"));
        pacer.submit(10L);

        pacer.tick();

        assertThat(queue.received).isEmpty();
        assertThat(pacer.isHolding(10L)).isTrue();
    }

    @Test
    void 꺼_두면_잡지_않고_바로_보낸다() {
        analysesOutstanding(5);
        AutoDraftPacer off = new AutoDraftPacer(false, jobs, drafts, queue, meterRegistry, clock);

        off.submit(10L);

        assertThat(queue.received).containsExactly(10L);
        assertThat(off.isHolding(10L)).isFalse();
    }

    @Test
    void 잡아_두는_동안_초안_대기열은_비어_있어_사용자_초안이_뒤에_서지_않는다() {
        analysesOutstanding(2);
        pacer.submit(10L);
        pacer.submit(11L);
        pacer.tick();

        // 사용자 요청 초안은 TripDraftController가 대기열에 바로 넣는다 — 앞에 자동 초안이 없다.
        queue.enqueue(500L);

        assertThat(queue.received).containsExactly(500L);
    }

    /** 받은 초안을 PROCESSING으로 두는 가짜 대기열. finish가 불리기 전까지는 "Gemini를 부르는 중"이다. */
    private static final class FakeDraftQueue implements DraftJobQueue {
        final List<Long> received = new ArrayList<>();
        final Map<Long, TripDraftStatus> statuses = new HashMap<>();
        boolean reject;
        boolean fail;
        Consumer<Long> onEnqueue = id -> {
        };
        int maxRunning;

        @Override
        public synchronized void enqueue(Long draftId) {
            onEnqueue.accept(draftId);
            if (reject) {
                throw new TaskRejectedException("가득 참");
            }
            if (fail) {
                throw new IllegalStateException("broker");
            }
            received.add(draftId);
            statuses.put(draftId, TripDraftStatus.PROCESSING);
            long running = statuses.values().stream().filter(s -> s == TripDraftStatus.PROCESSING).count();
            maxRunning = Math.max(maxRunning, (int) running);
        }

        synchronized Optional<TripDraftStatus> status(Long draftId) {
            return Optional.ofNullable(statuses.get(draftId));
        }

        synchronized void finish(Long draftId) {
            statuses.put(draftId, TripDraftStatus.READY);
        }

        synchronized void finishAll() {
            statuses.replaceAll((id, s) -> TripDraftStatus.READY);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-14T10:30:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

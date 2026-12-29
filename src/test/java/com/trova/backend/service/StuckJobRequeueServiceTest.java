package com.trova.backend.service;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.TripDraftStatus;
import com.trova.backend.queue.DraftJobQueue;
import com.trova.backend.queue.QueuedJobs;
import com.trova.backend.queue.ReplanJobQueue;
import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.TripDraftRepository;
import com.trova.backend.repository.TripReplanJobRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StuckJobRequeueServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 12, 12, 0);

    private final ProcessingJobRepository processingJobRepository = mock(ProcessingJobRepository.class);
    private final TripDraftRepository tripDraftRepository = mock(TripDraftRepository.class);
    private final TripReplanJobRepository tripReplanJobRepository = mock(TripReplanJobRepository.class);
    private final ShareJobQueue shareJobQueue = mock(ShareJobQueue.class);
    private final DraftJobQueue draftJobQueue = mock(DraftJobQueue.class);
    private final ReplanJobQueue replanJobQueue = mock(ReplanJobQueue.class);
    private final AutoDraftPacer autoDraftPacer = mock(AutoDraftPacer.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final QueuedJobs queuedJobs = new QueuedJobs(Clock.systemUTC());
    private StuckJobRequeueService service;

    @BeforeEach
    void setUp() {
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(any(), any(), any())).thenReturn(List.of());
        when(tripDraftRepository.findIdsByStatusAndUpdatedAtBetween(any(), any(), any())).thenReturn(List.of());
        when(tripReplanJobRepository.findIdsByStatusAndUpdatedAtBetween(any(), any(), any())).thenReturn(List.of());
        service = new StuckJobRequeueService(processingJobRepository, tripDraftRepository, tripReplanJobRepository,
                shareJobQueue, draftJobQueue, replanJobQueue, autoDraftPacer, queuedJobs, meterRegistry);
    }

    @Test
    void 대기열에서_차례를_기다리는_PENDING은_3분이_지나도_다시_넣지_않는다() {
        // 분석이 몰려 앞에 14개가 있으면 3분 넘게 기다리는 게 정상이다. 다시 넣으면 대기열 자리를 하나 더 차지한다.
        queuedJobs.add(QueuedJobs.Kind.SHARE, 1L);
        queuedJobs.add(QueuedJobs.Kind.DRAFT, 3L);
        queuedJobs.add(QueuedJobs.Kind.REPLAN, 4L);
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L, 5L));
        when(tripDraftRepository.findIdsByStatusAndUpdatedAtBetween(eq(TripDraftStatus.PENDING), any(), any())).thenReturn(List.of(3L));
        when(tripReplanJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(4L));

        assertThat(service.requeueStuckJobs(NOW)).isEqualTo(1);

        verify(shareJobQueue, never()).enqueue(1L);
        verify(shareJobQueue).enqueue(5L);
        verify(draftJobQueue, never()).enqueue(any());
        verify(replanJobQueue, never()).enqueue(any());
    }

    @Test
    void 재시작으로_대기열_기록을_잃은_PENDING은_다시_넣는다() {
        // 재시작 전 서버는 줄에 넣었지만, 새로 뜬 서버의 기록은 비어 있다.
        QueuedJobs beforeRestart = new QueuedJobs(Clock.systemUTC());
        beforeRestart.add(QueuedJobs.Kind.SHARE, 1L);
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L));

        assertThat(service.requeueStuckJobs(NOW)).isEqualTo(1);

        verify(shareJobQueue).enqueue(1L);
    }

    @Test
    void 처리_중에_멈춘_작업은_줄_기록이_있어도_다시_넣는다() {
        // 줄 기록은 PENDING에만 쓴다. PROCESSING 8분 무갱신은 외부 호출이 걸린 것일 수 있다.
        queuedJobs.add(QueuedJobs.Kind.SHARE, 2L);
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PROCESSING), any(), any())).thenReturn(List.of(2L));

        assertThat(service.requeueStuckJobs(NOW)).isEqualTo(1);

        verify(shareJobQueue).enqueue(2L);
    }

    @Test
    void 자동_초안_줄에서_잡아_둔_초안은_멈춘_작업으로_보내지_않는다() {
        when(tripDraftRepository.findIdsByStatusAndUpdatedAtBetween(eq(TripDraftStatus.PENDING), any(), any())).thenReturn(List.of(3L, 4L));
        when(autoDraftPacer.isHolding(3L)).thenReturn(true);

        assertThat(service.requeueStuckJobs(NOW)).isEqualTo(1);

        verify(draftJobQueue, never()).enqueue(3L);
        verify(draftJobQueue).enqueue(4L);
    }

    @Test
    void 오래_잡아_뒀다가_방금_내보낸_자동_초안은_다시_보내지_않는다() {
        // 진짜 줄 세우기로 5분 잡아 둔 뒤 내보낸다. 행은 만든 시각 그대로라 DB 조회로는 3분 넘은 PENDING이다.
        ProcessingJobRepository analyses = mock(ProcessingJobRepository.class);
        when(analyses.countByAnalysisFinishedAtIsNullAndStatusIn(any())).thenReturn(1L);
        Instant start = Instant.parse("2026-11-12T03:00:00Z");
        Clock[] clock = {Clock.fixed(start, ZoneOffset.UTC)};
        DraftJobQueue pacedQueue = mock(DraftJobQueue.class);
        AutoDraftPacer realPacer = new AutoDraftPacer(true, analyses, tripDraftRepository, pacedQueue, meterRegistry,
                new Clock() {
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
                        return clock[0].instant();
                    }
                });
        realPacer.submit(7L);
        clock[0] = Clock.fixed(start.plus(AutoDraftPacer.MAX_HOLD), ZoneOffset.UTC);
        realPacer.tick();
        verify(pacedQueue).enqueue(7L);

        StuckJobRequeueService withRealPacer = new StuckJobRequeueService(processingJobRepository, tripDraftRepository,
                tripReplanJobRepository, shareJobQueue, draftJobQueue, replanJobQueue, realPacer, queuedJobs, meterRegistry);
        when(tripDraftRepository.findIdsByStatusAndUpdatedAtBetween(eq(TripDraftStatus.PENDING), any(), any())).thenReturn(List.of(7L));

        assertThat(withRealPacer.requeueStuckJobs(NOW)).isZero();
        verify(draftJobQueue, never()).enqueue(7L);
    }

    private double requeued(String queue) {
        return meterRegistry.get("trova.queue.requeued").tag("queue", queue).counter().count();
    }

    @Test
    void 멈춘_작업을_각_대기열로_다시_보내고_지표를_올린다() {
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L));
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PROCESSING), any(), any())).thenReturn(List.of(2L));
        when(tripDraftRepository.findIdsByStatusAndUpdatedAtBetween(eq(TripDraftStatus.PENDING), any(), any())).thenReturn(List.of(3L));
        when(tripReplanJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PROCESSING), any(), any())).thenReturn(List.of(4L));

        int sent = service.requeueStuckJobs(NOW);

        assertThat(sent).isEqualTo(4);
        verify(shareJobQueue).enqueue(1L);
        verify(shareJobQueue).enqueue(2L);
        verify(draftJobQueue).enqueue(3L);
        verify(replanJobQueue).enqueue(4L);
        assertThat(requeued("share")).isEqualTo(2.0);
        assertThat(requeued("draft")).isEqualTo(1.0);
        assertThat(requeued("replan")).isEqualTo(1.0);
    }

    @Test
    void 대기는_3분_처리중은_8분_넘은_것만_정리기_15분_전까지_고른다() {
        service.requeueStuckJobs(NOW);

        LocalDateTime giveUp = NOW.minusMinutes(15);
        verify(processingJobRepository).findIdsByStatusAndUpdatedAtBetween(JobStatus.PENDING, giveUp, NOW.minusMinutes(3));
        verify(processingJobRepository).findIdsByStatusAndUpdatedAtBetween(JobStatus.PROCESSING, giveUp, NOW.minusMinutes(8));
        verify(tripDraftRepository).findIdsByStatusAndUpdatedAtBetween(TripDraftStatus.PENDING, giveUp, NOW.minusMinutes(3));
        verify(tripDraftRepository).findIdsByStatusAndUpdatedAtBetween(TripDraftStatus.PROCESSING, giveUp, NOW.minusMinutes(8));
        verify(tripReplanJobRepository).findIdsByStatusAndUpdatedAtBetween(JobStatus.PENDING, giveUp, NOW.minusMinutes(3));
        verify(tripReplanJobRepository).findIdsByStatusAndUpdatedAtBetween(JobStatus.PROCESSING, giveUp, NOW.minusMinutes(8));
    }

    @Test
    void 같은_작업은_한_번만_다시_보낸다() {
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L));

        service.requeueStuckJobs(NOW);
        int second = service.requeueStuckJobs(NOW.plusMinutes(1));

        assertThat(second).isZero();
        verify(shareJobQueue, times(1)).enqueue(1L);
    }

    @Test
    void 다시_보낸_기록은_15분이_지나면_지운다() {
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L));
        service.requeueStuckJobs(NOW);

        // 16분 뒤에도 같은 id가 다시 고르게 되면(정리기 기준을 넘긴 뒤라 실제로는 고르지 않는다) 기록은 이미 지워져 있다.
        int later = service.requeueStuckJobs(NOW.plusMinutes(16));

        assertThat(later).isEqualTo(1);
        verify(shareJobQueue, times(2)).enqueue(1L);
    }

    @Test
    void 한_건을_보내지_못해도_나머지는_보낸다() {
        when(processingJobRepository.findIdsByStatusAndUpdatedAtBetween(eq(JobStatus.PENDING), any(), any())).thenReturn(List.of(1L, 2L));
        doThrow(new IllegalStateException("broker")).when(shareJobQueue).enqueue(1L);

        int sent = service.requeueStuckJobs(NOW);

        assertThat(sent).isEqualTo(1);
        verify(shareJobQueue).enqueue(2L);
        assertThat(requeued("share")).isEqualTo(1.0);
    }

    @Test
    void 멈춘_작업이_없으면_아무것도_보내지_않는다() {
        assertThat(service.requeueStuckJobs(NOW)).isZero();
        verify(shareJobQueue, never()).enqueue(any());
        verify(draftJobQueue, never()).enqueue(any());
        verify(replanJobQueue, never()).enqueue(any());
        assertThat(requeued("share")).isZero();
    }
}

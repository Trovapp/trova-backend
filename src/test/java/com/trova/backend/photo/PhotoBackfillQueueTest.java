package com.trova.backend.photo;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;

class PhotoBackfillQueueTest {

    private final List<Runnable> tasks = new ArrayList<>();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void 작업이_실패해도_자리와_중복_표시를_비워_다시_넣을_수_있다() {
        PhotoBackfillQueue queue = new PhotoBackfillQueue(1, tasks::add, registry);

        assertThat(queue.offer(1L, () -> {
            throw new IllegalStateException("실패");
        })).isEqualTo(PhotoBackfillQueue.Outcome.QUEUED);
        assertThat(queue.offer(2L, () -> { })).isEqualTo(PhotoBackfillQueue.Outcome.FULL);
        tasks.remove(0).run();

        assertThat(queue.pending()).isZero();
        assertThat(queue.offer(1L, () -> { })).isEqualTo(PhotoBackfillQueue.Outcome.QUEUED);
        assertThat(registry.get("trova.heavy.backfill").tag("outcome", "full").counter().count()).isEqualTo(1);
    }

    @Test
    void 상한이_0이면_아무것도_넣지_않는다() {
        PhotoBackfillQueue queue = new PhotoBackfillQueue(0, tasks::add, registry);

        assertThat(queue.offer(1L, () -> { })).isEqualTo(PhotoBackfillQueue.Outcome.FULL);
        assertThat(tasks).isEmpty();
        assertThat(queue.pending()).isZero();
    }

    @Test
    void 실행기가_받지_않으면_자리를_돌려주고_FULL() {
        PhotoBackfillQueue queue = new PhotoBackfillQueue(1, task -> {
            throw new RejectedExecutionException("종료 중");
        }, registry);

        assertThat(queue.offer(1L, () -> { })).isEqualTo(PhotoBackfillQueue.Outcome.FULL);
        assertThat(queue.pending()).isZero();
    }
}

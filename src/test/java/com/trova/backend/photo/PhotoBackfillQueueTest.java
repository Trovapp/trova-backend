package com.trova.backend.photo;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
    void 닫을_때_처리_중인_작업은_끝날_때까지_잠깐_기다리고_기다리던_작업은_시작하지_않는다() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        PhotoBackfillQueue queue = new PhotoBackfillQueue(4, executor, registry);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstFinished = new AtomicBoolean();
        AtomicBoolean firstInterrupted = new AtomicBoolean();
        AtomicBoolean secondRan = new AtomicBoolean();
        queue.offer(1L, () -> {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
                firstFinished.set(true);
            } catch (InterruptedException e) {
                firstInterrupted.set(true);
                Thread.currentThread().interrupt();
            }
        });
        queue.offer(2L, () -> secondRan.set(true));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        releaser.start();

        queue.shutdown();

        assertThat(executor.isTerminated()).isTrue();
        assertThat(firstFinished).as("처리 중인 작업은 끊지 않고 끝낸다(한도만 쓰고 저장 못 하는 일을 줄임)").isTrue();
        assertThat(firstInterrupted).isFalse();
        assertThat(secondRan).as("닫는 중에는 기다리던 작업을 새로 시작하지 않는다").isFalse();
        assertThat(queue.pending()).isZero();
        releaser.join();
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

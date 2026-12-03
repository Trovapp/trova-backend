package com.trova.backend.limits;

import com.trova.backend.limits.HeavyWorkLimitsConfig.PhotoSearchExecutor;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PhotoSearchExecutorTest {

    @Test
    void 스레드는_사진_상한_개이고_쉬면_없애며_데몬이다() throws Exception {
        PhotoSearchExecutor executor = new HeavyWorkLimitsConfig().photoSearchExecutor(3);
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(3);
            assertThat(executor.getMaximumPoolSize()).isEqualTo(3);
            assertThat(executor.allowsCoreThreadTimeOut()).isTrue();
            assertThat(executor.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(30);

            AtomicReference<Thread> worker = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            executor.execute(() -> {
                worker.set(Thread.currentThread());
                ran.countDown();
            });
            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.get().isDaemon()).isTrue();
            assertThat(worker.get().getName()).startsWith("photo-search-");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void 상한이_0이하여도_스레드는_하나다() {
        PhotoSearchExecutor executor = new HeavyWorkLimitsConfig().photoSearchExecutor(0);
        try {
            assertThat(executor.getMaximumPoolSize()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void 꺼질_때는_새_작업을_막고_진행_중인_검색을_기다린다() throws Exception {
        // 검수 L1: 한도를 쓴 검색이 서버 종료로 저장 없이 사라지지 않게 잠깐 기다린다.
        PhotoSearchExecutor executor = new PhotoSearchExecutor(1, Duration.ofSeconds(5));
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        executor.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            finished.set(true);
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        executor.shutdownAndAwait();

        assertThat(finished).as("진행 중인 검색은 끝까지 돈다").isTrue();
        assertThat(executor.isTerminated()).isTrue();
        assertThatThrownBy(() -> executor.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void 기다려도_안_끝나면_끊는다() throws Exception {
        PhotoSearchExecutor executor = new PhotoSearchExecutor(1, Duration.ofMillis(100));
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        executor.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        executor.shutdownAndAwait();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted).isTrue();
    }
}

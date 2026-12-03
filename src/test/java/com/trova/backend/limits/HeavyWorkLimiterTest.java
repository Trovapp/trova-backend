package com.trova.backend.limits;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HeavyWorkLimiterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private HeavyWorkLimiter limiter(int maxConcurrent) {
        return new HeavyWorkLimiter("photo", maxConcurrent, Duration.ofMillis(30), 7, registry);
    }

    @Test
    void 상한_안에서는_자리를_주고_넘치면_짧게만_기다린_뒤_거절한다() {
        HeavyWorkLimiter limiter = limiter(2);

        HeavyWorkLimiter.Permit first = limiter.tryAcquire();
        HeavyWorkLimiter.Permit second = limiter.tryAcquire();
        long start = System.nanoTime();
        HeavyWorkLimiter.Permit third = limiter.tryAcquire();
        Duration waited = Duration.ofNanos(System.nanoTime() - start);

        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(third).isNull();
        assertThat(waited).isLessThan(Duration.ofSeconds(1));
        assertThat(registry.get("trova.heavy.active").tag("lane", "photo").gauge().value()).isEqualTo(2.0);
        assertThat(rejected("busy")).isEqualTo(1.0);
        assertThat(rejected("wait_timeout")).isZero();
        assertThat(registry.get("trova.heavy.max").tag("lane", "photo").gauge().value()).isEqualTo(2.0);
    }

    private double rejected(String reason) {
        return registry.get("trova.heavy.rejected").tag("lane", "photo").tag("reason", reason).counter().count();
    }

    @Test
    void 기다리다_마감한_거절은_까닭별로_세고_짧은_Retry_After를_담는다() {
        HeavyWorkLimiter limiter = new HeavyWorkLimiter("photo", 1, Duration.ofMillis(30), 30, 8, registry);

        HeavyWorkRejectedException timeout = limiter.rejection(HeavyWorkLimiter.Reason.WAIT_TIMEOUT);
        HeavyWorkRejectedException backfill = limiter.rejection(HeavyWorkLimiter.Reason.BACKFILL_RUNNING);
        HeavyWorkRejectedException busy = limiter.rejection();

        assertThat(timeout.retryAfterSeconds()).isEqualTo(8);
        assertThat(backfill.retryAfterSeconds()).isEqualTo(30);
        assertThat(busy.retryAfterSeconds()).isEqualTo(30);
        assertThat(rejected("wait_timeout")).isEqualTo(1.0);
        assertThat(rejected("backfill_running")).isEqualTo(1.0);
        assertThat(rejected("busy")).as("tryAcquire 뒤의 rejection()은 다시 세지 않는다").isZero();
    }

    @Test
    void 자리를_돌려주면_다음_요청이_받고_두_번_돌려줘도_한_번만_센다() {
        HeavyWorkLimiter limiter = limiter(1);

        HeavyWorkLimiter.Permit permit = limiter.tryAcquire();
        permit.close();
        permit.close();

        HeavyWorkLimiter.Permit next = limiter.tryAcquire();
        assertThat(next).isNotNull();
        assertThat(limiter.tryAcquire()).as("두 번 돌려줘도 자리는 하나만 늘어난다").isNull();
        assertThat(registry.get("trova.heavy.active").tag("lane", "photo").gauge().value()).isEqualTo(1.0);
    }

    @Test
    void 거절_예외는_다시_시도할_초를_담는다() {
        HeavyWorkLimiter limiter = limiter(1);

        HeavyWorkRejectedException rejection = limiter.rejection();

        assertThat(rejection.lane()).isEqualTo("photo");
        assertThat(rejection.retryAfterSeconds()).isEqualTo(7);
    }

    @Test
    void 뒤에서_도는_작업은_같은_자리를_기다려_받고_못_받아도_거절로_세지_않는다() {
        HeavyWorkLimiter limiter = limiter(1);
        HeavyWorkLimiter.Permit held = limiter.tryAcquire();

        assertThat(limiter.acquire(Duration.ofMillis(30))).as("요청이 자리를 잡고 있으면 상한을 넘지 않는다").isNull();
        assertThat(rejected("busy")).isZero();

        held.close();
        HeavyWorkLimiter.Permit background = limiter.acquire(Duration.ofMillis(30));
        assertThat(background).isNotNull();
        assertThat(limiter.tryAcquire()).as("뒤 작업도 같은 자리를 쓴다").isNull();
        background.close();
    }

    @Test
    void 뒤_작업이_먼저_기다리고_있어도_자리가_나면_기다리던_요청이_먼저_받는다() throws Exception {
        // 뒤 작업(최대 5초)이 먼저 자리를 기다리고, 그 뒤에 요청(최대 2초)이 기다린다. 자리가 하나 나면 요청이 받아야 한다(재검수 N2).
        HeavyWorkLimiter limiter = new HeavyWorkLimiter("photo", 1, Duration.ofSeconds(2), 7, registry);
        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AtomicReference<Thread> backgroundThread = new AtomicReference<>();
            Future<HeavyWorkLimiter.Permit> background = pool.submit(() -> {
                backgroundThread.set(Thread.currentThread());
                return limiter.acquire(Duration.ofSeconds(5));
            });
            awaitWaiting(backgroundThread);
            AtomicReference<Thread> requestThread = new AtomicReference<>();
            Future<HeavyWorkLimiter.Permit> request = pool.submit(() -> {
                requestThread.set(Thread.currentThread());
                return limiter.tryAcquire();
            });
            awaitWaiting(requestThread);

            held.close();

            HeavyWorkLimiter.Permit requestPermit = request.get(5, TimeUnit.SECONDS);
            assertThat(requestPermit).as("기다리던 요청이 자리를 먼저 받는다").isNotNull();
            assertThat(background.isDone()).as("뒤 작업은 요청이 돌려줄 때까지 자리를 받지 못한다").isFalse();
            requestPermit.close();
            HeavyWorkLimiter.Permit backgroundPermit = background.get(5, TimeUnit.SECONDS);
            assertThat(backgroundPermit).as("요청이 돌려준 뒤에는 뒤 작업이 받는다").isNotNull();
            backgroundPermit.close();
            assertThat(rejected("busy")).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitWaiting(AtomicReference<Thread> thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Thread t = thread.get();
            if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("기다리는 쪽이 대기 상태가 되지 않음");
    }

    @Test
    void 상한은_1_이상이어야_한다() {
        assertThatThrownBy(() -> limiter(0)).isInstanceOf(IllegalArgumentException.class);
    }
}

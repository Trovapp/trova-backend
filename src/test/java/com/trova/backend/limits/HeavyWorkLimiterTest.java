package com.trova.backend.limits;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;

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
        assertThat(registry.get("trova.heavy.rejected").tag("lane", "photo").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("trova.heavy.max").tag("lane", "photo").gauge().value()).isEqualTo(2.0);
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
    void 상한은_1_이상이어야_한다() {
        assertThatThrownBy(() -> limiter(0)).isInstanceOf(IllegalArgumentException.class);
    }
}

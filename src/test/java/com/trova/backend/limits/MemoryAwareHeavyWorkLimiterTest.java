package com.trova.backend.limits;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.OptionalDouble;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 사진 새 검색 제한을 남은 메모리 기준으로(T83). 기본 자리(base)는 지금처럼 늘 주고, 그 위(하드 상한까지)는 남은 메모리가 안전선 위이고
 * 메모리·CPU 압박이 낮을 때만 준다. 값을 못 읽으면 기본 자리만 — 지금과 같다.
 */
class MemoryAwareHeavyWorkLimiterTest {

    private static final double MIB = 1024 * 1024;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final FakeHost host = new FakeHost();

    private HeavyWorkLimiter limiter(int base, int hardMax) {
        MemoryHeadroomGate gate = new MemoryHeadroomGate(host, 200, 16, 1.0, 50.0);
        return new HeavyWorkLimiter("photo", base, hardMax, gate, Duration.ofMillis(20), 30, 8, registry);
    }

    @Test
    void 남은_메모리가_안전선_위이고_압박이_낮으면_기본_자리를_넘어_하드_상한까지_준다() {
        host.available = 300 * MIB;
        HeavyWorkLimiter limiter = limiter(2, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).as("기본 2를 넘은 세 번째").isNotNull();
        assertThat(limiter.tryAcquire()).as("네 번째(하드 상한)").isNotNull();
        assertThat(limiter.tryAcquire()).as("하드 상한 위는 메모리가 남아도 거절").isNull();
        assertThat(registry.get("trova.heavy.active").tag("lane", "photo").gauge().value()).isEqualTo(4.0);
        assertThat(registry.get("trova.heavy.max.hard").tag("lane", "photo").gauge().value()).isEqualTo(4.0);
        assertThat(extra("allow")).isEqualTo(2.0);
        assertThat(extra("hard_max")).isEqualTo(1.0);
    }

    @Test
    void 남은_메모리가_안전선_아래면_기본_자리만_준다() {
        host.available = 199 * MIB;
        HeavyWorkLimiter limiter = limiter(2, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(extra("low_memory")).isEqualTo(1.0);
        assertThat(rejected("busy")).isEqualTo(1.0);
    }

    @Test
    void 안전선과_같으면_받는다() {
        host.available = 200 * MIB;
        HeavyWorkLimiter limiter = limiter(1, 2);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNotNull();
    }

    @Test
    void 메모리_압박이_높으면_남은_메모리가_많아도_기본_자리만_준다() {
        host.available = 500 * MIB;
        host.memoryPressure = OptionalDouble.of(5.0);
        HeavyWorkLimiter limiter = limiter(1, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(extra("memory_pressure")).isEqualTo(1.0);
    }

    @Test
    void CPU_압박이_높으면_기본_자리만_준다() {
        host.available = 500 * MIB;
        host.cpuPressure = OptionalDouble.of(80.0);
        HeavyWorkLimiter limiter = limiter(1, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(extra("cpu_pressure")).isEqualTo(1.0);
    }

    @Test
    void 남은_메모리나_압박을_못_읽으면_지금처럼_기본_자리만_준다() {
        HeavyWorkLimiter memoryUnknown = limiter(1, 4);
        host.available = Double.NaN;
        assertThat(memoryUnknown.tryAcquire()).isNotNull();
        assertThat(memoryUnknown.tryAcquire()).isNull();

        host.available = 500 * MIB;
        host.memoryPressure = OptionalDouble.empty();
        HeavyWorkLimiter pressureUnknown = new HeavyWorkLimiter("photo2", 1, 4,
                new MemoryHeadroomGate(host, 200, 16, 1.0, 50.0), Duration.ofMillis(20), 30, 8, registry);
        assertThat(pressureUnknown.tryAcquire()).isNotNull();
        assertThat(pressureUnknown.tryAcquire()).isNull();

        assertThat(extra("unreadable")).isEqualTo(1.0);
    }

    /**
     * 서버 메모리가 넉넉해도 JVM 힙(운영 -Xmx144m, ExitOnOutOfMemoryError)이 모자라면 더 주지 않는다 — 힙이 넘치면 앱 전체가
     * 내려간다(T83 수정 1, 검증 지적 2).
     */
    @Test
    void 힙_여유가_기준_아래면_서버_메모리가_넉넉해도_기본_자리만_준다() {
        host.available = 900 * MIB;
        host.heapFree = OptionalDouble.of(15 * MIB);
        HeavyWorkLimiter limiter = limiter(1, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(extra("low_heap")).isEqualTo(1.0);
        assertThat(extra("allow")).isZero();
    }

    @Test
    void 힙_여유가_기준과_같으면_받는다() {
        host.available = 300 * MIB;
        host.heapFree = OptionalDouble.of(16 * MIB);
        HeavyWorkLimiter limiter = limiter(1, 2);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNotNull();
    }

    @Test
    void 힙_여유를_못_읽으면_더_주지_않는다() {
        host.available = 300 * MIB;
        host.heapFree = OptionalDouble.empty();
        HeavyWorkLimiter limiter = limiter(1, 4);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(extra("unreadable")).isEqualTo(1.0);
    }

    @Test
    void 힙_기준은_0_이상이어야_한다() {
        assertThatThrownBy(() -> new MemoryHeadroomGate(host, 200, -1, 1.0, 50.0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 뒤 작업은 100ms마다 다시 보지만, 더 준 자리 판단 지표는 한 번 기다리는 동안 처음 한 번만 센다(검증 지적 낮음). */
    @Test
    void 뒤_작업이_자리를_다시_봐도_더_준_자리_판단은_한_번만_센다() {
        host.available = 100 * MIB;
        HeavyWorkLimiter limiter = limiter(1, 2);
        HeavyWorkLimiter.Permit held = limiter.tryAcquire();

        assertThat(limiter.acquire(Duration.ofMillis(450))).isNull();

        assertThat(extra("low_memory")).isEqualTo(1.0);
        held.close();
    }

    @Test
    void 더_준_자리를_돌려주면_다시_메모리를_보고_준다() {
        host.available = 300 * MIB;
        HeavyWorkLimiter limiter = limiter(1, 2);
        HeavyWorkLimiter.Permit base = limiter.tryAcquire();
        HeavyWorkLimiter.Permit extraPermit = limiter.tryAcquire();
        assertThat(extraPermit).isNotNull();

        extraPermit.close();
        host.available = 100 * MIB;
        assertThat(limiter.tryAcquire()).as("돌려준 뒤 메모리가 줄었으면 주지 않는다").isNull();

        base.close();
        assertThat(limiter.tryAcquire()).as("기본 자리는 메모리와 상관없이 준다").isNotNull();
    }

    @Test
    void 뒤에서_도는_작업도_남은_메모리가_있으면_더_준_자리를_쓴다() {
        host.available = 300 * MIB;
        HeavyWorkLimiter limiter = limiter(1, 2);
        HeavyWorkLimiter.Permit held = limiter.tryAcquire();

        HeavyWorkLimiter.Permit background = limiter.acquire(Duration.ofMillis(30));
        assertThat(background).isNotNull();
        assertThat(limiter.acquire(Duration.ofMillis(30))).as("하드 상한").isNull();

        held.close();
        background.close();
        host.available = 100 * MIB;
        HeavyWorkLimiter.Permit first = limiter.acquire(Duration.ofMillis(30));
        assertThat(first).isNotNull();
        assertThat(limiter.acquire(Duration.ofMillis(30))).as("메모리가 모자라면 뒤 작업도 기본 자리만").isNull();
    }

    @Test
    void 끄면_하드_상한이_기본과_같아_지금과_같다() {
        host.available = 900 * MIB;
        HeavyWorkLimiter limiter = new HeavyWorkLimiter("photo", 2, Duration.ofMillis(20), 30, 8, registry);

        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNotNull();
        assertThat(limiter.tryAcquire()).isNull();
        assertThat(limiter.hardMax()).isEqualTo(2);
        assertThat(host.reads).as("끄면 호스트 값을 읽지도 않는다").isZero();
    }

    @Test
    void 기본_자리가_남으면_호스트_값을_읽지_않는다() {
        host.available = 300 * MIB;
        HeavyWorkLimiter limiter = limiter(2, 4);

        limiter.tryAcquire();
        limiter.tryAcquire();

        assertThat(host.reads).isZero();
    }

    @Test
    void 하드_상한은_기본보다_작을_수_없고_더_주려면_판단기가_있어야_한다() {
        assertThatThrownBy(() -> limiter(2, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyWorkLimiter("photo", 2, 4, null, Duration.ofMillis(20), 30, 8, registry))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private double extra(String outcome) {
        return registry.get("trova.heavy.extra").tag("lane", "photo").tag("outcome", outcome).counter().count();
    }

    private double rejected(String reason) {
        return registry.get("trova.heavy.rejected").tag("lane", "photo").tag("reason", reason).counter().count();
    }

    private static final class FakeHost implements HostResources {
        double available = Double.NaN;
        OptionalDouble heapFree = OptionalDouble.of(500 * MIB);
        OptionalDouble memoryPressure = OptionalDouble.of(0.0);
        OptionalDouble cpuPressure = OptionalDouble.of(0.0);
        int reads;

        @Override
        public OptionalDouble availableMemoryBytes() {
            reads++;
            return Double.isNaN(available) ? OptionalDouble.empty() : OptionalDouble.of(available);
        }

        @Override
        public OptionalDouble heapFreeBytes() {
            return heapFree;
        }

        @Override
        public OptionalDouble memoryPressureSomeAvg10() {
            return memoryPressure;
        }

        @Override
        public OptionalDouble cpuPressureSomeAvg10() {
            return cpuPressure;
        }
    }
}

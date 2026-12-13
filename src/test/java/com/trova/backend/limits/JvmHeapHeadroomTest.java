package com.trova.backend.limits;

import org.junit.jupiter.api.Test;

import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.OptionalDouble;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JVM 힙 여유(T83 수정 1): 힙 영역 중 상한이 가장 큰 곳(Serial·Parallel은 old 세대, G1은 Old Gen)의 상한 − 사용.
 * 운영(-Xmx144m, Serial)은 Tenured 상한이 96MiB라 전체 힙 144MiB가 아니라 Tenured가 먼저 찬다.
 */
class JvmHeapHeadroomTest {

    private static final long MIB = 1024 * 1024;

    @Test
    void 상한이_가장_큰_힙_영역의_상한에서_사용을_뺀다() {
        List<MemoryUsage> pools = List.of(
                new MemoryUsage(0, 30 * MIB, 38 * MIB, 38 * MIB),   // Eden
                new MemoryUsage(0, 2 * MIB, 4 * MIB, 4 * MIB),      // Survivor
                new MemoryUsage(0, 72 * MIB, 96 * MIB, 96 * MIB));  // Tenured

        assertThat(JvmHeapHeadroom.freeBytes(pools)).isEqualTo(OptionalDouble.of(24.0 * MIB));
    }

    @Test
    void 상한이_정해지지_않은_영역은_건너뛴다() {
        List<MemoryUsage> g1 = List.of(
                new MemoryUsage(0, 20 * MIB, 40 * MIB, -1),         // G1 Eden(상한 없음)
                new MemoryUsage(0, 50 * MIB, 60 * MIB, 144 * MIB)); // G1 Old Gen

        assertThat(JvmHeapHeadroom.freeBytes(g1)).isEqualTo(OptionalDouble.of(94.0 * MIB));
    }

    @Test
    void 상한을_아는_영역이_없으면_빈_값이다() {
        assertThat(JvmHeapHeadroom.freeBytes(List.of(new MemoryUsage(0, 1, 2, -1)))).isEmpty();
        assertThat(JvmHeapHeadroom.freeBytes(List.of())).isEmpty();
    }

    @Test
    void 지금_JVM에서도_값을_읽는다() {
        assertThat(JvmHeapHeadroom.current()).isPresent();
    }
}

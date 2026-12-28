package com.trova.backend.limits;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;

/**
 * JVM 힙 여유(T83 수정 1). 힙 영역 중 상한이 가장 큰 곳의 상한 − 사용을 돌려준다 — Serial·Parallel은 old 세대(Tenured),
 * G1은 Old Gen이다. 운영(-Xmx144m, Serial)에서 OutOfMemoryError는 전체 힙(144MiB)이 아니라 Tenured(상한 96MiB)가 찰 때
 * 나므로 전체 힙 max − used보다 이 값이 정확하다. old 세대 사용은 Full GC 전까지 죽은 객체도 포함해 실제보다 크게 잡힌다
 * (더 주는 쪽이 아니라 덜 주는 쪽으로 틀린다). 읽지 못하면 빈 값.
 */
public final class JvmHeapHeadroom {

    private JvmHeapHeadroom() {
    }

    /** 지금 JVM의 힙 여유(바이트). */
    public static OptionalDouble current() {
        try {
            List<MemoryUsage> usages = new ArrayList<>();
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP && pool.isValid()) {
                    MemoryUsage usage = pool.getUsage();
                    if (usage != null) {
                        usages.add(usage);
                    }
                }
            }
            return freeBytes(usages);
        } catch (RuntimeException e) {
            return OptionalDouble.empty();
        }
    }

    /** 상한(max)을 아는 영역 중 상한이 가장 큰 곳의 max − used. 상한을 아는 영역이 없으면 빈 값. */
    static OptionalDouble freeBytes(List<MemoryUsage> heapPools) {
        MemoryUsage largest = null;
        for (MemoryUsage usage : heapPools) {
            if (usage.getMax() > 0 && (largest == null || usage.getMax() > largest.getMax())) {
                largest = usage;
            }
        }
        if (largest == null) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(Math.max(0, largest.getMax() - largest.getUsed()));
    }
}

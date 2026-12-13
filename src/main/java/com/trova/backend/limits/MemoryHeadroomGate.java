package com.trova.backend.limits;

import java.util.OptionalDouble;

/**
 * 무거운 작업을 기본 자리 위로 하나 더 받아도 되는지(T83). 남은 메모리가 안전선 이상이고, JVM 힙 여유가 힙 기준 이상이고(수정 1),
 * 메모리 압박과 CPU 압박이 각 상한 이하일 때만 ALLOW. 값을 하나라도 못 읽으면 UNREADABLE(더 주지 않음 — 지금처럼 고정 개수).
 * 근거는 docs/memory-diet/07-memory-aware-limits/design.md, ADR 0066.
 */
public class MemoryHeadroomGate {

    private static final double MIB = 1024.0 * 1024.0;

    /** 판단 결과(지표 trova.heavy.extra outcome 라벨). */
    public enum Decision {
        ALLOW("allow"), LOW_MEMORY("low_memory"), LOW_HEAP("low_heap"), MEMORY_PRESSURE("memory_pressure"),
        CPU_PRESSURE("cpu_pressure"), UNREADABLE("unreadable");

        private final String tag;

        Decision(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    private final HostResources host;
    private final double minFreeBytes;
    private final double minHeapFreeBytes;
    private final double maxMemoryPressure;
    private final double maxCpuPressure;

    /**
     * @param minFreeMib        남은 메모리 안전선(MiB) — 이 값 이상이어야 더 준다
     * @param minHeapFreeMib    JVM 힙(old 세대) 여유 기준(MiB) — 이 값 이상이어야 더 준다
     * @param maxMemoryPressure PSI memory some avg10(%) 상한 — 넘으면 더 주지 않는다
     * @param maxCpuPressure    PSI cpu some avg10(%) 상한 — 넘으면 더 주지 않는다(100이면 사실상 보지 않음)
     */
    public MemoryHeadroomGate(HostResources host, long minFreeMib, long minHeapFreeMib, double maxMemoryPressure,
                              double maxCpuPressure) {
        if (minFreeMib < 0) {
            throw new IllegalArgumentException("남은 메모리 안전선은 0 이상이어야 합니다: " + minFreeMib);
        }
        if (minHeapFreeMib < 0) {
            throw new IllegalArgumentException("힙 여유 기준은 0 이상이어야 합니다: " + minHeapFreeMib);
        }
        this.host = host;
        this.minFreeBytes = minFreeMib * MIB;
        this.minHeapFreeBytes = minHeapFreeMib * MIB;
        this.maxMemoryPressure = maxMemoryPressure;
        this.maxCpuPressure = maxCpuPressure;
    }

    public Decision decide() {
        OptionalDouble available = host.availableMemoryBytes();
        if (available.isEmpty()) {
            return Decision.UNREADABLE;
        }
        if (available.getAsDouble() < minFreeBytes) {
            return Decision.LOW_MEMORY;
        }
        OptionalDouble heapFree = host.heapFreeBytes();
        if (heapFree.isEmpty()) {
            return Decision.UNREADABLE;
        }
        if (heapFree.getAsDouble() < minHeapFreeBytes) {
            return Decision.LOW_HEAP;
        }
        OptionalDouble memoryPressure = host.memoryPressureSomeAvg10();
        if (memoryPressure.isEmpty()) {
            return Decision.UNREADABLE;
        }
        if (memoryPressure.getAsDouble() > maxMemoryPressure) {
            return Decision.MEMORY_PRESSURE;
        }
        OptionalDouble cpuPressure = host.cpuPressureSomeAvg10();
        if (cpuPressure.isEmpty()) {
            return Decision.UNREADABLE;
        }
        if (cpuPressure.getAsDouble() > maxCpuPressure) {
            return Decision.CPU_PRESSURE;
        }
        return Decision.ALLOW;
    }
}

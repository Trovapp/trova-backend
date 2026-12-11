package com.trova.backend.limits;

import java.util.OptionalDouble;

/**
 * 무거운 작업을 더 받을지 판단할 때 보는 서버 자원 값(T83). 못 읽으면 비어 있고 예외를 던지지 않는다.
 * 운영 구현은 {@link CgroupHostResources}(cgroup v2 먼저, 없으면 /proc — HostProcMetrics와 같은 파일).
 */
public interface HostResources {

    /** 새로 쓸 수 있는 메모리(바이트). */
    OptionalDouble availableMemoryBytes();

    /** PSI memory some avg10(%) — 최근 10초 동안 메모리를 기다리며 멈춘 시간 비율. */
    OptionalDouble memoryPressureSomeAvg10();

    /** PSI cpu some avg10(%) — 최근 10초 동안 CPU를 기다린 시간 비율. */
    OptionalDouble cpuPressureSomeAvg10();
}

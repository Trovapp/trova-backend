package com.trova.backend.limits;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalDouble;

/**
 * 남은 메모리·압박을 파일에서 읽는다(T83, docs/memory-diet/07-memory-aware-limits/design.md).
 *
 * - 남은 메모리: cgroup v2 `memory.max`가 숫자면 `memory.max − memory.current + memory.stat inactive_file`(비울 수 있는 파일
 *   캐시를 남은 것으로 — 한계 측정의 "남은 메모리"와 같은 정의). `max`이거나 없으면(운영 VM의 systemd 서비스·맥 로컬)
 *   `/proc/meminfo` MemAvailable — HostProcMetrics(ADR 0042)가 지표로 내는 값과 같다.
 * - 압박: 메모리 상한이 걸린 cgroup이면 그 cgroup의 `memory.pressure`·`cpu.pressure`, 아니면 `/proc/pressure/*`.
 * - 같은 파일은 1초 안에 한 번만 읽는다(무거운 요청이 몰릴 때만 불리지만 파일 읽기를 줄인다). 읽기 실패는 빈 값.
 */
public class CgroupHostResources implements HostResources {

    static final long CACHE_NANOS = 1_000_000_000L;

    private final Path cgroup;
    private final Path proc;
    private final Map<Path, Cached> cache = new HashMap<>();

    public CgroupHostResources(Path cgroup, Path proc) {
        this.cgroup = cgroup;
        this.proc = proc;
    }

    @Override
    public OptionalDouble availableMemoryBytes() {
        OptionalDouble limit = cgroupMemoryLimit();
        if (limit.isPresent()) {
            OptionalDouble current = number(read(cgroup.resolve("memory.current")));
            if (current.isPresent()) {
                double inactiveFile = keyValue(read(cgroup.resolve("memory.stat")), "inactive_file").orElse(0);
                return OptionalDouble.of(limit.getAsDouble() - current.getAsDouble() + inactiveFile);
            }
        }
        OptionalDouble kib = keyValue(read(proc.resolve("meminfo")), "MemAvailable");
        return kib.isPresent() ? OptionalDouble.of(kib.getAsDouble() * 1024) : OptionalDouble.empty();
    }

    /** 파일이 아니라 지금 JVM의 메모리 영역에서 읽는다(캐시하지 않음 — 메서드 호출이라 싸다). */
    @Override
    public OptionalDouble heapFreeBytes() {
        return JvmHeapHeadroom.current();
    }

    @Override
    public OptionalDouble memoryPressureSomeAvg10() {
        return pressure("memory");
    }

    @Override
    public OptionalDouble cpuPressureSomeAvg10() {
        return pressure("cpu");
    }

    private OptionalDouble cgroupMemoryLimit() {
        return number(read(cgroup.resolve("memory.max")));
    }

    private OptionalDouble pressure(String resource) {
        if (cgroupMemoryLimit().isPresent()) {
            String text = read(cgroup.resolve(resource + ".pressure"));
            if (text != null) {
                return someAvg10(text);
            }
        }
        return someAvg10(read(proc.resolve("pressure").resolve(resource)));
    }

    /** "some avg10=0.90 avg60=... total=123" 줄의 avg10. */
    static OptionalDouble someAvg10(String text) {
        if (text == null) {
            return OptionalDouble.empty();
        }
        for (String line : text.split("\n")) {
            if (!line.startsWith("some ")) {
                continue;
            }
            for (String part : line.split("\\s+")) {
                if (part.startsWith("avg10=")) {
                    return parse(part.substring("avg10=".length()));
                }
            }
        }
        return OptionalDouble.empty();
    }

    /** "Key: 123 kB" 또는 "key 123" 줄의 첫 숫자. */
    static OptionalDouble keyValue(String text, String key) {
        if (text == null) {
            return OptionalDouble.empty();
        }
        for (String line : text.split("\n")) {
            String[] parts = line.trim().split("[:\\s]+");
            if (parts.length >= 2 && parts[0].equals(key)) {
                return parse(parts[1]);
            }
        }
        return OptionalDouble.empty();
    }

    /** 파일 전체가 숫자 하나일 때("max"·빈 값·숫자 아님은 빈 값). */
    static OptionalDouble number(String text) {
        return text == null ? OptionalDouble.empty() : parse(text.trim());
    }

    private static OptionalDouble parse(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) ? OptionalDouble.of(parsed) : OptionalDouble.empty();
        } catch (NumberFormatException e) {
            return OptionalDouble.empty();
        }
    }

    private synchronized String read(Path file) {
        long now = System.nanoTime();
        Cached cached = cache.get(file);
        if (cached != null && now - cached.at < CACHE_NANOS) {
            return cached.text;
        }
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException | RuntimeException e) {
            text = null;
        }
        cache.put(file, new Cached(now, text));
        return text;
    }

    private record Cached(long at, String text) {
    }
}

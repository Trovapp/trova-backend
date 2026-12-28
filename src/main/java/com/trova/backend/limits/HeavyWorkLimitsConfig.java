package com.trova.backend.limits;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 무거운 경로별 동시 처리 상한(#593, ADR 0066). 지금은 장소 사진의 새 검색(카카오 이미지 최대 12장 받기·줄이기 + Gemini) 하나다.
 * 값은 application.yml의 app.heavy-limits.* (환경 변수로 조절).
 */
@Configuration
public class HeavyWorkLimitsConfig {

    /** 남은 메모리·압박 읽기(T83): cgroup v2 먼저, 상한이 없으면 /proc(HostProcMetrics와 같은 파일). */
    @Bean
    public HostResources hostResources() {
        return new CgroupHostResources(Path.of("/sys/fs/cgroup"), Path.of("/proc"));
    }

    /**
     * 사진 새 검색 자리. max-concurrent까지는 늘 주고, memory-aware가 켜져 있으면 그 위 hard-max까지는 남은 메모리가 min-free-mib
     * 이상이고 JVM 힙(old 세대) 여유가 min-heap-free-mib 이상이고 메모리·CPU 압박(PSI some avg10)이 각 상한 이하일 때만 준다
     * (T83, docs/memory-diet/07-memory-aware-limits/design.md, ADR 0066).
     * 끄면 max-concurrent 고정(T83 전과 같음).
     */
    @Bean
    public HeavyWorkLimiter photoWorkLimiter(
            @Value("${app.heavy-limits.photo.max-concurrent:2}") int maxConcurrent,
            @Value("${app.heavy-limits.photo.wait-ms:50}") long waitMs,
            @Value("${app.heavy-limits.retry-after-seconds:30}") int retryAfterSeconds,
            @Value("${app.heavy-limits.photo.wait-retry-after-seconds:8}") int waitRetryAfterSeconds,
            @Value("${app.heavy-limits.photo.memory-aware.enabled:true}") boolean memoryAware,
            @Value("${app.heavy-limits.photo.memory-aware.hard-max:4}") int hardMax,
            @Value("${app.heavy-limits.photo.memory-aware.min-free-mib:200}") long minFreeMib,
            @Value("${app.heavy-limits.photo.memory-aware.min-heap-free-mib:16}") long minHeapFreeMib,
            @Value("${app.heavy-limits.photo.memory-aware.max-memory-pressure:1.0}") double maxMemoryPressure,
            @Value("${app.heavy-limits.photo.memory-aware.max-cpu-pressure:50.0}") double maxCpuPressure,
            HostResources hostResources,
            MeterRegistry registry
    ) {
        if (!memoryAware || hardMax <= maxConcurrent) {
            return new HeavyWorkLimiter("photo", maxConcurrent, Duration.ofMillis(waitMs), retryAfterSeconds,
                    waitRetryAfterSeconds, registry);
        }
        MemoryHeadroomGate gate = new MemoryHeadroomGate(hostResources, minFreeMib, minHeapFreeMib, maxMemoryPressure,
                maxCpuPressure);
        return new HeavyWorkLimiter("photo", maxConcurrent, hardMax, gate, Duration.ofMillis(waitMs), retryAfterSeconds,
                waitRetryAfterSeconds, registry);
    }

    /**
     * 요청이 시작한 사진 새 검색을 요청 스레드 밖에서 돌리는 실행기(#603). 요청은 정해진 시간만 기다리고, 넘으면 503 + Retry-After로
     * 끝나며 검색은 여기서 끝까지 돌아 저장한다. 작업은 photoWorkLimiter 자리를 잡은 뒤에만 넣으므로 동시에 하드 상한 개 이하다 —
     * 스레드도 하드 상한 개로 두고(남은 메모리 기준을 끄면 기본 상한), 쉬면 없앤다(메모리). 서버가 꺼질 때는 새 작업을 받지 않고
     * 진행 중인 검색을 최대 SHUTDOWN_WAIT 기다린다(한도를 쓴 검색이 저장 없이 사라지지 않게). 그래도 안 끝나면 버린다.
     */
    @Bean(name = "photoSearchExecutor", destroyMethod = "shutdownAndAwait")
    public PhotoSearchExecutor photoSearchExecutor(HeavyWorkLimiter photoWorkLimiter) {
        return new PhotoSearchExecutor(photoWorkLimiter.hardMax(), PhotoSearchExecutor.SHUTDOWN_WAIT);
    }

    /** 사진 새 검색 실행기 — 스레드 상한 개, 쉬면 30초 뒤 없앰, 데몬, 꺼질 때 잠깐 기다림. */
    public static final class PhotoSearchExecutor extends ThreadPoolExecutor {

        static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(15);

        private final Duration shutdownWait;

        PhotoSearchExecutor(int maxConcurrent, Duration shutdownWait) {
            super(Math.max(1, maxConcurrent), Math.max(1, maxConcurrent), 30, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(), threadFactory());
            allowCoreThreadTimeOut(true);
            this.shutdownWait = shutdownWait;
        }

        private static ThreadFactory threadFactory() {
            AtomicInteger seq = new AtomicInteger();
            return runnable -> {
                Thread thread = new Thread(runnable, "photo-search-" + seq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
        }

        /** 새 작업을 막고 진행 중인 검색을 shutdownWait까지 기다린다. 넘으면 끊는다. */
        public void shutdownAndAwait() {
            shutdown();
            try {
                if (!awaitTermination(shutdownWait.toMillis(), TimeUnit.MILLISECONDS)) {
                    shutdownNow();
                }
            } catch (InterruptedException e) {
                shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}

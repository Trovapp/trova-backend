package com.trova.backend.limits;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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

    @Bean
    public HeavyWorkLimiter photoWorkLimiter(
            @Value("${app.heavy-limits.photo.max-concurrent:2}") int maxConcurrent,
            @Value("${app.heavy-limits.photo.wait-ms:50}") long waitMs,
            @Value("${app.heavy-limits.retry-after-seconds:30}") int retryAfterSeconds,
            @Value("${app.heavy-limits.photo.wait-retry-after-seconds:8}") int waitRetryAfterSeconds,
            MeterRegistry registry
    ) {
        return new HeavyWorkLimiter("photo", maxConcurrent, Duration.ofMillis(waitMs), retryAfterSeconds,
                waitRetryAfterSeconds, registry);
    }

    /**
     * 요청이 시작한 사진 새 검색을 요청 스레드 밖에서 돌리는 실행기(#603). 요청은 정해진 시간만 기다리고, 넘으면 503 + Retry-After로
     * 끝나며 검색은 여기서 끝까지 돌아 저장한다. 작업은 photoWorkLimiter 자리를 잡은 뒤에만 넣으므로 동시에 상한 개 이하다 —
     * 스레드도 상한 개로 두고, 쉬면 없앤다(메모리). 서버가 꺼질 때는 새 작업을 받지 않고 진행 중인 검색을 최대
     * SHUTDOWN_WAIT 기다린다(한도를 쓴 검색이 저장 없이 사라지지 않게). 그래도 안 끝나면 버린다.
     */
    @Bean(name = "photoSearchExecutor", destroyMethod = "shutdownAndAwait")
    public PhotoSearchExecutor photoSearchExecutor(@Value("${app.heavy-limits.photo.max-concurrent:2}") int maxConcurrent) {
        return new PhotoSearchExecutor(maxConcurrent, PhotoSearchExecutor.SHUTDOWN_WAIT);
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

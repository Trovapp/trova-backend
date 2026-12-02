package com.trova.backend.limits;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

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
            @Value("${app.heavy-limits.retry-after-seconds:10}") int retryAfterSeconds,
            MeterRegistry registry
    ) {
        return new HeavyWorkLimiter("photo", maxConcurrent, Duration.ofMillis(waitMs), retryAfterSeconds, registry);
    }
}

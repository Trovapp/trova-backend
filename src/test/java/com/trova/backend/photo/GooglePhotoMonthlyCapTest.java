package com.trova.backend.photo;

import com.trova.backend.limits.UsageCounter;
import com.trova.backend.repository.PhotoApiUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class GooglePhotoMonthlyCapTest {

    @Autowired
    private PhotoApiUsageRepository usageRepository;
    @Autowired
    private UsageCounter counter;

    @BeforeEach
    void clean() {
        usageRepository.deleteAll();
    }

    private GooglePhotoMonthlyCap cap(int limit, String instant) {
        return new GooglePhotoMonthlyCap(counter, limit, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void 상한_900에_닿으면_더_잡지_않는다() {
        GooglePhotoMonthlyCap cap = cap(900, "2026-12-10T00:00:00Z");
        for (int i = 0; i < 449; i++) {
            assertThat(cap.tryReserve(2)).isTrue();
        }
        assertThat(cap.usedThisMonth()).isEqualTo(898);
        assertThat(cap.tryReserve(2)).isTrue();
        assertThat(cap.usedThisMonth()).isEqualTo(900);

        assertThat(cap.tryReserve(1)).isFalse();
        assertThat(cap.tryReserve(2)).isFalse();
        assertThat(cap.usedThisMonth()).isEqualTo(900);
    }

    @Test
    void 남은_수보다_많이_잡으려_하면_하나도_잡지_않는다() {
        GooglePhotoMonthlyCap cap = cap(3, "2026-12-10T00:00:00Z");
        assertThat(cap.tryReserve(2)).isTrue();
        assertThat(cap.tryReserve(2)).isFalse();
        assertThat(cap.usedThisMonth()).isEqualTo(2);
        assertThat(cap.tryReserve(1)).isTrue();
        assertThat(cap.usedThisMonth()).isEqualTo(3);
    }

    @Test
    void 동시에_요청해도_상한을_넘지_않는다() throws Exception {
        GooglePhotoMonthlyCap cap = cap(21, "2026-12-10T00:00:00Z");
        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> task = () -> {
                    start.await();
                    return cap.tryReserve(2);
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            int granted = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    granted++;
                }
            }
            assertThat(granted).isEqualTo(10);
            assertThat(cap.usedThisMonth()).isEqualTo(20);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 달이_바뀌면_다시_열린다_태평양_시간_기준() {
        GooglePhotoMonthlyCap november = cap(2, "2026-11-30T12:00:00Z");
        assertThat(november.tryReserve(2)).isTrue();
        assertThat(november.tryReserve(1)).isFalse();

        // 한국 12월 1일 오전 9시(UTC 0시)는 태평양 시간으로 아직 11월 30일이다 — 구글 청구 달과 맞춘다.
        GooglePhotoMonthlyCap koreaFirstDay = cap(2, "2026-12-01T00:00:00Z");
        assertThat(koreaFirstDay.tryReserve(1)).isFalse();

        GooglePhotoMonthlyCap december = cap(2, "2026-12-01T09:00:00Z");
        assertThat(december.tryReserve(2)).isTrue();
        assertThat(december.usedThisMonth()).isEqualTo(2);
    }
}

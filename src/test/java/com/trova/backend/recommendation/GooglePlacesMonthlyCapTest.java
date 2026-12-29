package com.trova.backend.recommendation;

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
class GooglePlacesMonthlyCapTest {

    @Autowired
    private PhotoApiUsageRepository usageRepository;

    @Autowired
    private UsageCounter counter;

    @BeforeEach
    void clean() {
        usageRepository.deleteAll();
    }

    private GooglePlacesMonthlyCap cap(int limit, String instant) {
        return new GooglePlacesMonthlyCap(counter, limit, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void 딱_상한까지_잡고_하나_넘으면_막는다() {
        GooglePlacesMonthlyCap cap = cap(3, "2026-12-10T00:00:00Z");

        assertThat(cap.tryReserve()).isTrue();
        assertThat(cap.tryReserve()).isTrue();
        assertThat(cap.tryReserve()).isTrue();
        assertThat(cap.tryReserve()).isFalse();
        assertThat(cap.usedThisMonth()).isEqualTo(3);
    }

    @Test
    void 사진_상한과_따로_센다() {
        GooglePlacesMonthlyCap cap = cap(3, "2026-12-10T00:00:00Z");
        cap.tryReserve();

        assertThat(cap.currentKey()).isEqualTo("google-places:2026-12");
        assertThat(usageRepository.findById("google-photo:2026-12")).isEmpty();
    }

    @Test
    void 달은_태평양_시간으로_바뀐다() {
        // 한국 1월 1일 9시(UTC 0시)는 태평양에서 아직 12월 31일이다.
        assertThat(cap(3, "2027-01-01T00:00:00Z").currentKey()).isEqualTo("google-places:2026-12");
        assertThat(cap(3, "2027-01-01T08:00:00Z").currentKey()).isEqualTo("google-places:2027-01");
    }

    @Test
    void 동시에_요청해도_상한을_넘지_않는다() throws Exception {
        GooglePlacesMonthlyCap cap = cap(17, "2026-12-10T00:00:00Z");
        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> task = () -> {
                    start.await();
                    return cap.tryReserve();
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
            assertThat(granted).isEqualTo(17);
            assertThat(cap.usedThisMonth()).isEqualTo(17);
        } finally {
            pool.shutdownNow();
        }
    }
}

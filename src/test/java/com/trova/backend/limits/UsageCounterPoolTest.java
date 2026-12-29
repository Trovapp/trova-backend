package com.trova.backend.limits;

import com.trova.backend.repository.PhotoApiUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 연결 풀의 연결이 모두 바깥 트랜잭션에 잡혀 있어도 사용량 기록이 연결을 하나 더 빌리지 않아 막히지 않는지(ADR 0079).
 * 따로 커밋하려고 새 트랜잭션을 열면 열 개 모두 열한 번째 연결을 기다리다 연결 대기 시간(30초) 뒤에 실패한다.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.datasource.hikari.connection-timeout=30000"
})
class UsageCounterPoolTest {

    static final int POOL = 10;
    static final String KEY = "gemini:2026-12-29";

    @Autowired
    PhotoApiUsageRepository usageRepository;

    @Autowired
    UsageCounter counter;

    @Autowired
    PlatformTransactionManager transactionManager;

    @BeforeEach
    void clean() {
        assertThat(counter.awaitPendingWrites(5_000)).isTrue();
        usageRepository.deleteAll();
    }

    @Test
    void 연결_10개가_모두_바깥_트랜잭션이어도_기다리지_않고_끝난다() throws Exception {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        CyclicBarrier allHoldConnection = new CyclicBarrier(POOL);
        CyclicBarrier allReserved = new CyclicBarrier(POOL);
        ExecutorService pool = Executors.newFixedThreadPool(POOL);
        AtomicInteger reserved = new AtomicInteger();
        long started = System.nanoTime();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < POOL; i++) {
                futures.add(pool.submit(() -> outer.executeWithoutResult(status -> {
                    // 바깥 트랜잭션이 연결을 실제로 쥐게 한 뒤 열 개가 모두 쥘 때까지 기다린다.
                    usageRepository.count();
                    await(allHoldConnection);
                    if (counter.tryReserve(KEY, 2, 15)) {
                        reserved.incrementAndGet();
                    }
                    // 모두 잡은 뒤에 더하고 돌려준다(더하기는 상한 없이 바로 몫을 쓰므로 순서를 고정한다).
                    await(allReserved);
                    counter.add(KEY, 1);
                    counter.release(KEY, 1);
                    counter.raiseTo("gemini-raise:2026-12-29", 3);
                    counter.used(KEY);
                })));
            }
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(elapsedMillis).isLessThan(10_000);
        // 상한 15, 한 번에 2씩: 7번만 잡힌다.
        assertThat(reserved.get()).isEqualTo(7);
        assertThat(counter.awaitPendingWrites(10_000)).isTrue();
        // 잡은 14 + 더한 10 - 돌려준 10.
        assertThat(usageRepository.findUsed(KEY)).contains(14);
        assertThat(usageRepository.findUsed("gemini-raise:2026-12-29")).contains(3);
    }

    @Test
    void 바깥_트랜잭션_안과_밖에서_동시에_마지막_몫을_잡아도_상한을_넘지_않는다() throws Exception {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        int threads = 24;
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger reserved = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                boolean inside = i % 2 == 0;
                futures.add(pool.submit(() -> {
                    await(start);
                    boolean ok = inside
                            ? Boolean.TRUE.equals(outer.execute(status -> counter.tryReserve(KEY, 1, 7)))
                            : counter.tryReserve(KEY, 1, 7);
                    if (ok) {
                        reserved.incrementAndGet();
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(reserved.get()).isEqualTo(7);
        assertThat(counter.used(KEY)).isEqualTo(7);
        assertThat(counter.awaitPendingWrites(10_000)).isTrue();
        assertThat(usageRepository.findUsed(KEY)).contains(7);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

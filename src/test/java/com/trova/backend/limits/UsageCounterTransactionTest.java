package com.trova.backend.limits;

import com.trova.backend.repository.PhotoApiUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 바깥 트랜잭션 안에서 몫을 잡아도 공용 줄의 잠금은 UPDATE 한 문장 동안만 쥐고, 바깥이 롤백돼도 잡은 몫은 남는지(ADR 0079).
 * 장소 담기(TripService)처럼 트랜잭션 안에서 Google·임베딩을 부르는 경로가 그렇게 쓴다. Postgres 판은 상속해서 다시 돈다.
 */
@SpringBootTest
class UsageCounterTransactionTest {

    static final String KEY = "google-places:2026-12";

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
    void 바깥_트랜잭션이_롤백돼도_잡은_몫은_남는다() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        outer.executeWithoutResult(status -> {
            assertThat(counter.tryReserve(KEY, 1, 10)).isTrue();
            assertThat(counter.tryReserve(KEY, 2, 10)).isTrue();
            status.setRollbackOnly();
        });

        // 이미 보낸 요청의 몫이 사라지면 상한을 넘게 된다.
        assertThat(counter.used(KEY)).isEqualTo(3);
    }

    @Test
    void 바깥_트랜잭션이_끝나지_않아도_다른_요청은_공용_줄을_기다리지_않는다() throws Exception {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            outer.executeWithoutResult(status -> {
                assertThat(counter.tryReserve(KEY, 1, 10)).isTrue();
                // 바깥은 아직 열려 있다(HTTP 호출·임베딩을 기다리는 중이라고 본다). 다른 요청이 같은 줄을 바로 잡아야 한다.
                long started = System.nanoTime();
                Future<Boolean> second = other.submit(() -> counter.tryReserve(KEY, 1, 10));
                try {
                    assertThat(second.get(5, TimeUnit.SECONDS)).isTrue();
                } catch (Exception e) {
                    throw new AssertionError("다른 요청이 바깥 트랜잭션의 잠금을 기다렸다", e);
                }
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_000);
            });
        } finally {
            other.shutdownNow();
        }
        assertThat(counter.used(KEY)).isEqualTo(2);
    }

    @Test
    void 상한은_바깥_트랜잭션과_상관없이_지킨다() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        outer.executeWithoutResult(status -> {
            assertThat(counter.tryReserve(KEY, 2, 3)).isTrue();
            assertThat(counter.tryReserve(KEY, 2, 3)).isFalse();
            assertThat(counter.tryReserve(KEY, 1, 3)).isTrue();
        });

        assertThat(counter.used(KEY)).isEqualTo(3);
    }

    @Test
    void 바깥_트랜잭션_안에서_돌려준_몫은_바로_다시_잡을_수_있다() {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        outer.executeWithoutResult(status -> {
            assertThat(counter.tryReserve(KEY, 1, 1)).isTrue();
            assertThat(counter.tryReserve(KEY, 1, 1)).isFalse();
            counter.release(KEY, 1);
            assertThat(counter.used(KEY)).isZero();
            assertThat(counter.tryReserve(KEY, 1, 1)).isTrue();
        });

        assertThat(counter.awaitPendingWrites(5_000)).isTrue();
        assertThat(usageRepository.findUsed(KEY)).contains(1);
    }
}

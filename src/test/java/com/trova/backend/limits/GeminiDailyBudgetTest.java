package com.trova.backend.limits;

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
class GeminiDailyBudgetTest {

    @Autowired
    private PhotoApiUsageRepository usageRepository;

    @Autowired
    private UsageCounter counter;

    @BeforeEach
    void clean() {
        usageRepository.deleteAll();
    }

    private GeminiDailyBudget budget(int daily, int reserve, int embedding, String instant) {
        return new GeminiDailyBudget(counter, daily, reserve, embedding,
                Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void 부가_기능은_분석_몫을_뺀_상한에서_멈추고_분석은_전체_상한까지_쓴다() {
        GeminiDailyBudget budget = budget(10, 4, 100, "2026-12-28T12:00:00Z");

        for (int i = 0; i < 6; i++) {
            assertThat(budget.tryReserveExtra(1)).isTrue();
        }
        // 딱 상한(6)까지는 잡히고 하나 넘으면 막힌다.
        assertThat(budget.usedToday()).isEqualTo(6);
        assertThat(budget.extraHasRoom()).isFalse();
        assertThat(budget.tryReserveExtra(1)).isFalse();
        assertThat(budget.usedToday()).isEqualTo(6);

        // 분석은 남은 몫을 쓴다.
        assertThat(budget.analysisHasRoom()).isTrue();
        budget.recordAnalysis(3);
        assertThat(budget.analysisHasRoom()).isTrue();
        budget.recordAnalysis(1);
        assertThat(budget.usedToday()).isEqualTo(10);
        assertThat(budget.analysisHasRoom()).isFalse();
    }

    @Test
    void 분석이_먼저_많이_쓰면_부가_기능이_더_일찍_멈춘다() {
        GeminiDailyBudget budget = budget(10, 4, 100, "2026-12-28T12:00:00Z");
        budget.recordAnalysis(5);

        assertThat(budget.tryReserveExtra(1)).isTrue();
        assertThat(budget.tryReserveExtra(1)).isFalse();
        assertThat(budget.usedToday()).isEqualTo(6);
    }

    @Test
    void 구글이_소진을_알리면_오늘_남은_몫이_0이_된다() {
        GeminiDailyBudget budget = budget(10, 4, 100, "2026-12-28T12:00:00Z");
        budget.tryReserveExtra(2);

        budget.markExhausted();

        assertThat(budget.usedToday()).isEqualTo(10);
        assertThat(budget.analysisHasRoom()).isFalse();
        assertThat(budget.tryReserveExtra(1)).isFalse();
    }

    @Test
    void 날은_태평양_자정에_바뀐다() {
        // 2026-12-29 07:59 UTC는 태평양 12-28 23:59, 08:00 UTC는 12-29 00:00(한국 17시)이다.
        GeminiDailyBudget before = budget(3, 1, 100, "2026-12-29T07:59:00Z");
        GeminiDailyBudget after = budget(3, 1, 100, "2026-12-29T08:00:00Z");
        assertThat(before.tryReserveExtra(2)).isTrue();
        assertThat(before.tryReserveExtra(1)).isFalse();

        assertThat(after.tryReserveExtra(2)).isTrue();
        assertThat(before.generationKey()).isEqualTo("gemini:2026-12-28");
        assertThat(after.generationKey()).isEqualTo("gemini:2026-12-29");
    }

    @Test
    void 임베딩은_생성_몫과_따로_센다() {
        GeminiDailyBudget budget = budget(10, 4, 5, "2026-12-28T12:00:00Z");

        assertThat(budget.tryReserveEmbedding(5)).isTrue();
        assertThat(budget.tryReserveEmbedding(1)).isFalse();
        assertThat(budget.usedToday()).isZero();
        assertThat(budget.tryReserveExtra(1)).isTrue();
    }

    @Test
    void 동시에_잡아도_부가_기능_상한을_넘지_않는다() throws Exception {
        GeminiDailyBudget budget = budget(30, 9, 100, "2026-12-28T12:00:00Z");
        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> task = () -> {
                    start.await();
                    return budget.tryReserveExtra(1);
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
            assertThat(granted).isEqualTo(21);
            assertThat(budget.usedToday()).isEqualTo(21);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 부가_기능이_잡은_몫과_실제_시도_수의_차이를_맞춘다() {
        GeminiDailyBudget budget = budget(10, 4, 100, "2026-12-28T12:00:00Z");

        assertThat(budget.tryReserveExtra(1)).isTrue();
        // 형식이 틀려 한 번 더 불렀다: 더 쓴 1번을 상한 없이 더한다.
        budget.settleExtra(1, 2);
        assertThat(budget.usedToday()).isEqualTo(2);

        assertThat(budget.tryReserveExtra(1)).isTrue();
        // 파이썬이 Gemini를 부르기 전에 끝났다: 잡은 몫을 돌려준다.
        budget.settleExtra(1, 0);
        assertThat(budget.usedToday()).isEqualTo(2);

        budget.settleExtra(1, 1);
        assertThat(budget.usedToday()).isEqualTo(2);
    }
}

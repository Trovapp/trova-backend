package com.trova.backend.service;

import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.limits.UsageCounter;
import com.trova.backend.repository.PhotoApiUsageRepository;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class AiUsageLimitsTest {

    @Autowired
    private PhotoApiUsageRepository usageRepository;

    @Autowired
    private UsageCounter counter;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private GeminiDailyBudget realBudget;

    private final GeminiDailyBudget budget = mock(GeminiDailyBudget.class);

    @BeforeEach
    void clean() {
        assertThat(counter.awaitPendingWrites(5_000)).isTrue();
        usageRepository.deleteAll();
        when(budget.extraHasRoom()).thenReturn(true);
    }

    private AiUsageLimits limits(int chatTurns, int drafts, String instant) {
        return limits(chatTurns, drafts, 10, instant);
    }

    private AiUsageLimits limits(int chatTurns, int drafts, int itineraries, String instant) {
        return new AiUsageLimits(counter, budget, chatTurns, drafts, itineraries,
                Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    void 대화는_딱_상한까지_쓰고_하나_넘으면_429_문장으로_막는다() {
        AiUsageLimits limits = limits(3, 5, "2026-12-28T03:00:00Z");
        limits.consumeChatTurn(1L);
        limits.consumeChatTurn(1L);
        limits.consumeChatTurn(1L);

        assertThatThrownBy(() -> limits.consumeChatTurn(1L))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 AI 대화를 3번 모두 사용했어요. 내일 다시 시도해주세요.");
        // 다른 사용자는 따로 센다.
        limits.consumeChatTurn(2L);
    }

    @Test
    void 초안도_사용자별로_하루_상한을_센다() {
        AiUsageLimits limits = limits(20, 2, "2026-12-28T03:00:00Z");
        limits.consumeDraft(1L);
        limits.consumeDraft(1L);

        assertThatThrownBy(() -> limits.consumeDraft(1L))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 일정 만들기를 2번 모두 사용했어요. 내일 다시 시도해주세요.");
        // 대화 횟수와는 따로다.
        limits.consumeChatTurn(1L);
    }

    @Test
    void 한국_자정이_지나면_다시_쓸_수_있다() {
        // UTC 14:59는 한국 23:59, 15:00은 다음 날 0시다.
        limits(1, 1, "2026-12-28T14:59:00Z").consumeChatTurn(1L);
        assertThatThrownBy(() -> limits(1, 1, "2026-12-28T14:59:30Z").consumeChatTurn(1L))
                .isInstanceOf(QuotaExceededException.class);

        limits(1, 1, "2026-12-28T15:00:00Z").consumeChatTurn(1L);
    }

    @Test
    void 서버_몫이_바닥나면_사용자_횟수를_깎지_않고_다시_차는_시각을_알려_준다() {
        when(budget.extraHasRoom()).thenReturn(false);
        // 한국 12시: Gemini는 오늘 17시에 다시 찬다.
        AiUsageLimits noon = limits(3, 5, "2026-12-28T03:00:00Z");
        assertThatThrownBy(() -> noon.consumeChatTurn(1L))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 AI 사용량이 모두 찼어요. 오늘 오후 5시 뒤에 다시 시도해주세요.");
        // 한국 20시: 다음은 내일 17시다.
        assertThatThrownBy(() -> limits(3, 5, "2026-12-28T11:00:00Z").consumeDraft(1L))
                .hasMessage("오늘 AI 사용량이 모두 찼어요. 내일 오후 5시 뒤에 다시 시도해주세요.");
        // 태평양 서머타임에는 16시에 찬다.
        assertThatThrownBy(() -> limits(3, 5, "2026-07-01T03:00:00Z").consumeDraft(1L))
                .hasMessage("오늘 AI 사용량이 모두 찼어요. 오늘 오후 4시 뒤에 다시 시도해주세요.");

        assertThat(usageRepository.count()).isZero();
    }

    @Test
    void 사용자_문장에는_대시를_쓰지_않는다() {
        when(budget.extraHasRoom()).thenReturn(false);
        String message = limits(1, 1, "2026-12-28T03:00:00Z").serverBusyMessage();
        assertThat(message).doesNotContain("-", "—", "–");
    }

    @Test
    void 같은_사용자가_동시에_보내도_상한을_넘지_않는다() throws Exception {
        AiUsageLimits limits = limits(7, 5, "2026-12-28T03:00:00Z");
        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> task = () -> {
                    start.await();
                    try {
                        limits.consumeChatTurn(9L);
                        return true;
                    } catch (QuotaExceededException e) {
                        return false;
                    }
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
            assertThat(granted).isEqualTo(7);
            assertThat(counter.used("chat-u:2026-12-28:9")).isEqualTo(7);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 접수_트랜잭션이_롤백되면_초안_횟수를_돌려주고_커밋되면_남긴다() {
        AiUsageLimits limits = limits(20, 5, "2026-12-28T03:00:00Z");
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status -> {
            limits.consumeDraft(1L);
            status.setRollbackOnly();
        });
        // 바깥 트랜잭션 안에서 잡은 몫과 돌려주기는 바깥이 끝난 뒤 DB에 쓴다(UsageCounter).
        assertThat(counter.awaitPendingWrites(5_000)).isTrue();
        assertThat(counter.used("draft-u:2026-12-28:1")).isZero();

        tx.executeWithoutResult(status -> limits.consumeDraft(1L));
        assertThat(counter.used("draft-u:2026-12-28:1")).isEqualTo(1);
    }

    @Test
    void 부르지_못한_대화_턴은_횟수를_돌려준다() {
        AiUsageLimits limits = limits(1, 5, "2026-12-28T03:00:00Z");
        limits.consumeChatTurn(1L);
        limits.refundChatTurn(1L);

        limits.consumeChatTurn(1L);
        assertThat(counter.used("chat-u:2026-12-28:1")).isEqualTo(1);
    }

    @Test
    void 한_사용자의_21번째_대화_턴은_429_문장이고_다른_사용자의_영상_분석은_시작할_수_있다() {
        AiUsageLimits limits = new AiUsageLimits(counter, realBudget, 20, 5, 10,
                Clock.fixed(Instant.parse("2026-12-28T03:00:00Z"), ZoneOffset.UTC));
        for (int i = 0; i < 20; i++) {
            limits.consumeChatTurn(1L);
            // 서비스가 한 턴마다 부르기 전에 잡는 서버 몫(첫 호출 1회).
            assertThat(realBudget.tryReserveExtra(1)).isTrue();
        }

        assertThatThrownBy(() -> limits.consumeChatTurn(1L))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 AI 대화를 20번 모두 사용했어요. 내일 다시 시도해주세요.");
        assertThat(realBudget.usedToday()).isEqualTo(20);
        assertThat(realBudget.analysisHasRoom()).isTrue();
        assertThat(realBudget.extraHasRoom()).isTrue();
    }

    @Test
    void 영상_일정_생성은_사용자_상한에서_멈추고_넘친_요청은_서버_몫을_잡지_않는다() {
        AiUsageLimits limits = limits(20, 5, 3, "2026-12-28T03:00:00Z");
        when(budget.tryReserveExtra(1)).thenReturn(true);

        for (int i = 0; i < 3; i++) {
            limits.consumeVideoItinerary(1L, 1);
        }
        assertThatThrownBy(() -> limits.consumeVideoItinerary(1L, 1))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 영상 일정 만들기를 3번 모두 사용했어요. 내일 다시 시도해주세요.");

        // 넘친 네 번째는 서버 부가 몫을 건드리지 않는다. 다른 사용자는 자기 상한을 그대로 쓴다.
        verify(budget, times(3)).tryReserveExtra(1);
        assertThat(counter.used("itin-u:2026-12-28:1")).isEqualTo(3);
        limits.consumeVideoItinerary(2L, 1);
        assertThat(counter.used("itin-u:2026-12-28:2")).isEqualTo(1);
    }

    @Test
    void 서버_몫이_없으면_영상_일정_생성은_429_문장이고_사용자_횟수를_돌려준다() {
        AiUsageLimits limits = limits(20, 5, 1, "2026-12-28T03:00:00Z");
        when(budget.tryReserveExtra(1)).thenReturn(false);

        assertThatThrownBy(() -> limits.consumeVideoItinerary(1L, 1))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("오늘 AI 사용량이 모두 찼어요. 오늘 오후 5시 뒤에 다시 시도해주세요.");
        assertThat(counter.used("itin-u:2026-12-28:1")).isZero();

        when(budget.tryReserveExtra(1)).thenReturn(true);
        limits.consumeVideoItinerary(1L, 1);
        limits.refundVideoItinerary(1L, 1);
        verify(budget).settleExtra(1, 0);
        assertThat(counter.used("itin-u:2026-12-28:1")).isZero();
    }

    @Test
    void 이틀_넘게_지난_사용자별_줄만_지우고_서버_전체_줄은_남긴다() {
        counter.add("chat-u:2026-12-25:1", 3);
        counter.add("draft-u:2026-12-25:12", 1);
        counter.add("chat-u:2026-12-26:1", 2);
        counter.add("chat-u:2026-12-28:1", 1);
        counter.add("gemini:2026-12-20", 100);
        counter.add("itin-u:2026-12-25:3", 1);

        int deleted = limits(20, 5, "2026-12-28T03:00:00Z").purgeOldUserKeys();

        assertThat(deleted).isEqualTo(3);
        assertThat(counter.used("chat-u:2026-12-25:1")).isZero();
        assertThat(counter.used("chat-u:2026-12-26:1")).isEqualTo(2);
        assertThat(counter.used("chat-u:2026-12-28:1")).isEqualTo(1);
        assertThat(counter.used("gemini:2026-12-20")).isEqualTo(100);
    }
}

package com.trova.backend.service;

import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.limits.UsageCounter;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Gemini를 부르는 부가 기능(대화·일정 초안·영상 일정 생성)의 받기 전 확인(ADR 0079).
 * 사용자별 하루 횟수는 한국 날짜로 DB에 세어 서버를 다시 띄워도 남는다. 서버 전체 몫이 바닥났으면
 * 사용자 횟수를 깎기 전에 먼저 막는다. 넘으면 QuotaExceededException이라 429와 안내 문장으로 답한다.
 */
@Service
public class AiUsageLimits {

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");

    private final UsageCounter counter;
    private final GeminiDailyBudget geminiBudget;
    private final int chatTurnsPerDay;
    private final int draftsPerDay;
    private final int itinerariesPerDay;
    private final Clock clock;

    @Autowired
    public AiUsageLimits(
            UsageCounter counter,
            GeminiDailyBudget geminiBudget,
            @Value("${app.quota.chat-turns-per-day:20}") int chatTurnsPerDay,
            @Value("${app.quota.drafts-per-day:5}") int draftsPerDay,
            @Value("${app.quota.itineraries-per-day:10}") int itinerariesPerDay
    ) {
        this(counter, geminiBudget, chatTurnsPerDay, draftsPerDay, itinerariesPerDay, Clock.systemUTC());
    }

    AiUsageLimits(UsageCounter counter, GeminiDailyBudget geminiBudget, int chatTurnsPerDay, int draftsPerDay,
                  int itinerariesPerDay, Clock clock) {
        this.counter = counter;
        this.geminiBudget = geminiBudget;
        this.chatTurnsPerDay = chatTurnsPerDay;
        this.draftsPerDay = draftsPerDay;
        this.itinerariesPerDay = itinerariesPerDay;
        this.clock = clock;
    }

    /** 대화 한 턴을 쓴다. 한 턴은 Gemini를 최대 2번 부른다. */
    public void consumeChatTurn(Long userId) {
        requireServerRoom();
        if (!counter.tryReserve(userKey("chat-u:", userId), 1, chatTurnsPerDay)) {
            throw new QuotaExceededException("오늘 AI 대화를 " + chatTurnsPerDay + "번 모두 사용했어요. 내일 다시 시도해주세요.");
        }
    }

    /** 서버 몫이 없어 Gemini를 부르지 않은 대화 턴의 횟수를 돌려준다. */
    public void refundChatTurn(Long userId) {
        counter.release(userKey("chat-u:", userId), 1);
    }

    /**
     * 일정 초안 만들기 한 번을 쓴다. 한 번에 Gemini를 최대 4번 부른다.
     * 횟수는 따로 커밋되므로(UsageCounter) 접수 트랜잭션 안에서 부르면 그 트랜잭션이 롤백될 때 돌려준다.
     */
    public void consumeDraft(Long userId) {
        requireServerRoom();
        String key = userKey("draft-u:", userId);
        if (!counter.tryReserve(key, 1, draftsPerDay)) {
            throw new QuotaExceededException("오늘 일정 만들기를 " + draftsPerDay + "번 모두 사용했어요. 내일 다시 시도해주세요.");
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        counter.release(key, 1);
                    }
                }
            });
        }
    }

    /**
     * 영상 일정 생성(POST /api/places/videos/{jobId}/itinerary) 한 번을 쓴다. 사용자 하루 횟수를 먼저 잡고, 그다음 서버 부가 몫
     * extraCalls번을 잡는다. 사용자 상한에 걸리면 서버 몫은 건드리지 않아 다른 사용자 몫이 남는다. 서버 몫이 없으면 사용자 횟수를 돌려준다.
     */
    public void consumeVideoItinerary(Long userId, int extraCalls) {
        requireServerRoom();
        String key = userKey("itin-u:", userId);
        if (!counter.tryReserve(key, 1, itinerariesPerDay)) {
            throw new QuotaExceededException("오늘 영상 일정 만들기를 " + itinerariesPerDay + "번 모두 사용했어요. 내일 다시 시도해주세요.");
        }
        if (!geminiBudget.tryReserveExtra(extraCalls)) {
            counter.release(key, 1);
            throw new QuotaExceededException(serverBusyMessage());
        }
    }

    /** 받은 영상 일정 생성을 시작하지 못했을 때(대기열 거절) 사용자 횟수와 서버 몫을 돌려준다. */
    public void refundVideoItinerary(Long userId, int extraCalls) {
        counter.release(userKey("itin-u:", userId), 1);
        geminiBudget.settleExtra(extraCalls, 0);
    }

    /**
     * 이틀 넘게 지난 사용자별 하루 횟수 줄을 지운다. 사용자 키는 날마다 새로 생겨 쌓인다. 날짜가 같은 길이라 글자 비교로 고른다.
     * 서버 전체 줄(gemini:날짜 등)은 하루 한두 줄이라 남긴다(관리 화면에서 지난 사용량을 볼 수 있게).
     */
    public int purgeOldUserKeys() {
        LocalDate cutoff = LocalDate.now(clock.withZone(KOREA)).minusDays(2);
        return counter.deleteBefore("chat-u:", "chat-u:" + cutoff) + counter.deleteBefore("draft-u:", "draft-u:" + cutoff)
                + counter.deleteBefore("itin-u:", "itin-u:" + cutoff);
    }

    private void requireServerRoom() {
        if (!geminiBudget.extraHasRoom()) {
            throw new QuotaExceededException(serverBusyMessage());
        }
    }

    /** Gemini 한도가 다시 차는 때(태평양 자정)를 한국 시각으로 알려 준다. */
    String serverBusyMessage() {
        ZoneId pacific = ZoneId.of("America/Los_Angeles");
        ZonedDateTime reset = LocalDate.now(clock.withZone(pacific)).plusDays(1).atStartOfDay(pacific)
                .withZoneSameInstant(KOREA);
        String day = reset.toLocalDate().equals(LocalDate.now(clock.withZone(KOREA))) ? "오늘" : "내일";
        int hour = reset.getHour();
        String time = (hour < 12 ? "오전 " : "오후 ") + (hour % 12 == 0 ? 12 : hour % 12) + "시";
        return "오늘 AI 사용량이 모두 찼어요. " + day + " " + time + " 뒤에 다시 시도해주세요.";
    }

    private String userKey(String prefix, Long userId) {
        return prefix + LocalDate.now(clock.withZone(KOREA)) + ":" + userId;
    }
}

package com.trova.backend.service;

import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.limits.UsageCounter;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Gemini를 부르는 부가 기능(대화·일정 초안)의 받기 전 확인(ADR 0079).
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
    private final Clock clock;

    @Autowired
    public AiUsageLimits(
            UsageCounter counter,
            GeminiDailyBudget geminiBudget,
            @Value("${app.quota.chat-turns-per-day:20}") int chatTurnsPerDay,
            @Value("${app.quota.drafts-per-day:5}") int draftsPerDay
    ) {
        this(counter, geminiBudget, chatTurnsPerDay, draftsPerDay, Clock.systemUTC());
    }

    AiUsageLimits(UsageCounter counter, GeminiDailyBudget geminiBudget, int chatTurnsPerDay, int draftsPerDay,
                  Clock clock) {
        this.counter = counter;
        this.geminiBudget = geminiBudget;
        this.chatTurnsPerDay = chatTurnsPerDay;
        this.draftsPerDay = draftsPerDay;
        this.clock = clock;
    }

    /** 대화 한 턴을 쓴다. 한 턴은 Gemini를 최대 2번 부른다. */
    public void consumeChatTurn(Long userId) {
        requireServerRoom();
        if (!counter.tryReserve(userKey("chat-u:", userId), 1, chatTurnsPerDay)) {
            throw new QuotaExceededException("오늘 AI 대화를 " + chatTurnsPerDay + "번 모두 사용했어요. 내일 다시 시도해주세요.");
        }
    }

    /** 일정 초안 만들기 한 번을 쓴다. 한 번에 Gemini를 최대 4번 부른다. 접수 트랜잭션 안에서 부르면 접수가 취소될 때 함께 돌아간다. */
    public void consumeDraft(Long userId) {
        requireServerRoom();
        if (!counter.tryReserve(userKey("draft-u:", userId), 1, draftsPerDay)) {
            throw new QuotaExceededException("오늘 일정 만들기를 " + draftsPerDay + "번 모두 사용했어요. 내일 다시 시도해주세요.");
        }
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

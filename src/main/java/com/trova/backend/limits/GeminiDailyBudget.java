package com.trova.backend.limits;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Gemini 무료 하루 한도를 서버 전체에서 지킨다(ADR 0079).
 *
 * 생성 모델 시도 횟수를 하루 한 줄로 센다. 영상 분석(파이썬 파이프라인)은 전체 상한(daily-limit)까지 쓰고,
 * 대화·일정 초안·사진·말로 다듬기 같은 부가 기능은 분석 몫(analysis-reserve)을 뺀 데까지만 쓴다.
 * 한 줄에 같이 세므로 부가 기능이 먼저 멈추고, 분석이 적은 날 남는 몫은 부가 기능이 쓸 수 있다.
 * 부가 기능은 부르기 전에 잡고(tryReserveExtra), 분석은 파이썬이 끝난 뒤 기록을 보고 더한다(recordAnalysis).
 *
 * 임베딩은 모델이 달라 구글 한도도 따로라 다른 줄(embedding-daily-limit)로 센다.
 * 날은 구글 기준인 태평양 자정에 바뀐다(한국 17시).
 */
@Service
public class GeminiDailyBudget {

    static final ZoneId GEMINI_ZONE = ZoneId.of("America/Los_Angeles");

    private final UsageCounter counter;
    private final int dailyLimit;
    private final int extraLimit;
    private final int embeddingLimit;
    private final Clock clock;

    @Autowired
    public GeminiDailyBudget(
            UsageCounter counter,
            @Value("${app.gemini.daily-limit:450}") int dailyLimit,
            @Value("${app.gemini.analysis-reserve:150}") int analysisReserve,
            @Value("${app.gemini.embedding-daily-limit:900}") int embeddingLimit
    ) {
        this(counter, dailyLimit, analysisReserve, embeddingLimit, Clock.systemUTC());
    }

    GeminiDailyBudget(UsageCounter counter, int dailyLimit, int analysisReserve, int embeddingLimit, Clock clock) {
        this.counter = counter;
        this.dailyLimit = dailyLimit;
        this.extraLimit = Math.max(0, dailyLimit - analysisReserve);
        this.embeddingLimit = embeddingLimit;
        this.clock = clock;
    }

    /** 부가 기능의 생성 호출 count번을 잡는다. 부가 기능 상한을 넘게 되면 하나도 잡지 않고 false. */
    public boolean tryReserveExtra(int count) {
        return counter.tryReserve(generationKey(), count, extraLimit);
    }

    /** 잡지 않고 본다. 요청을 받기 전에 한도가 남았는지 확인해 429로 바로 알려 주려고. */
    public boolean extraHasRoom() {
        return counter.used(generationKey()) < extraLimit;
    }

    /** 영상 분석을 새로 시작해도 되는지. 전체 상한까지 쓸 수 있다. */
    public boolean analysisHasRoom() {
        return counter.used(generationKey()) < dailyLimit;
    }

    /** 파이썬 파이프라인이 이미 보낸 생성 호출을 더한다. 이미 일어난 호출이라 상한으로 막지 않는다. */
    public void recordAnalysis(int attempts) {
        counter.add(generationKey(), attempts);
    }

    /**
     * 부가 기능이 시작 전에 reserved번 잡아 두고 실제로 actual번 보냈을 때 차이를 맞춘다. 더 보냈으면 상한 없이 더하고
     * (이미 일어난 호출), 덜 보냈으면 돌려준다. 파이썬 자식 프로세스는 끝난 뒤에야 시도 수를 알 수 있어서다.
     */
    public void settleExtra(int reserved, int actual) {
        if (actual > reserved) {
            counter.add(generationKey(), actual - reserved);
        } else if (actual < reserved) {
            counter.release(generationKey(), reserved - actual);
        }
    }

    /** 구글이 하루 한도 소진을 알려 왔다. 오늘 남은 몫을 0으로 만들어 다른 요청이 헛되이 부르지 않게 한다. */
    public void markExhausted() {
        counter.raiseTo(generationKey(), dailyLimit);
    }

    /** 임베딩 문장 count개를 잡는다. 구글은 묶음 요청도 문장 수로 센다. */
    public boolean tryReserveEmbedding(int count) {
        return counter.tryReserve(embeddingKey(), count, embeddingLimit);
    }

    public int usedToday() {
        return counter.used(generationKey());
    }

    public int dailyLimit() {
        return dailyLimit;
    }

    public int extraLimit() {
        return extraLimit;
    }

    String generationKey() {
        return "gemini:" + today();
    }

    String embeddingKey() {
        return "gemini-embed:" + today();
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(GEMINI_ZONE));
    }
}

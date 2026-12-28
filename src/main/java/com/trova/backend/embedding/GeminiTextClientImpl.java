package com.trova.backend.embedding;

import com.trova.backend.limits.GeminiDailyBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 짧은 문장 생성. 요청·응답 형식, 모델 이름, 20초 읽기 제한은 SpringAiConfig의 ChatModel이 맡는다(#243) —
 * 예전엔 이 클래스가 Gemini REST 요청·응답 레코드와 타임아웃을 직접 만들었다.
 */
@Component
public class GeminiTextClientImpl implements GeminiTextClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiTextClientImpl.class);

    private final ChatModel chatModel;
    // 서버 전체 하루 몫(ADR 0079). null이면 세지 않는다(단위 테스트).
    private final GeminiDailyBudget budget;

    GeminiTextClientImpl(ChatModel chatModel) {
        this(chatModel, null);
    }

    @Autowired
    public GeminiTextClientImpl(ChatModel chatModel, GeminiDailyBudget budget) {
        this.chatModel = chatModel;
        this.budget = budget;
    }

    @Override
    public Optional<String> generate(String prompt) {
        if (budget != null && !budget.tryReserveExtra(1)) {
            log.warn("Gemini 하루 몫이 남지 않아 문장 생성을 건너뜀");
            return Optional.empty();
        }
        try {
            return text(chatModel.call(new Prompt(prompt)));
        } catch (Exception e) {
            log.warn("Gemini 텍스트 생성 실패", e);
            return Optional.empty();
        }
    }

    static Optional<String> text(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(response.getResult().getOutput().getText()).map(String::trim);
    }
}

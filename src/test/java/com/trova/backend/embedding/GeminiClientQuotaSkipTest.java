package com.trova.backend.embedding;

import com.trova.backend.limits.GeminiDailyBudget;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 하루 몫이 없으면 임베딩·짧은 문장 생성이 Gemini를 부르지 않고 빈 값으로 건너뛰는지(ADR 0079). */
class GeminiClientQuotaSkipTest {

    @Test
    void 임베딩_몫이_없으면_요청을_보내지_않고_빈_값이다() {
        RestClient.Builder builder = RestClient.builder();
        // 기대한 요청이 없으므로 요청을 보내면 MockRestServiceServer가 실패시킨다.
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.tryReserveEmbedding(1)).thenReturn(false);
        when(budget.tryReserveEmbedding(2)).thenReturn(false);
        GeminiEmbeddingClientImpl client = new GeminiEmbeddingClientImpl("test-key", builder, budget);

        assertThat(client.embed("카페")).isEmpty();
        assertThat(client.embedBatch(List.of("카페", "공원"))).isEmpty();

        server.verify();
        verify(budget).tryReserveEmbedding(2);
    }

    @Test
    void 문장_생성_몫이_없으면_모델을_부르지_않고_빈_값이다() {
        ChatModel chatModel = mock(ChatModel.class);
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.tryReserveExtra(1)).thenReturn(false);

        assertThat(new GeminiTextClientImpl(chatModel, budget).generate("p")).isEmpty();

        verify(chatModel, never()).call(any(Prompt.class));
    }
}

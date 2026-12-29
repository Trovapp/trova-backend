package com.trova.backend.conversation;

import com.trova.backend.controller.ConversationController;
import com.trova.backend.controller.QuotaExceededHandler;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.service.AiUsageLimits;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.CurrentUserService;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 대화 하루 상한에 걸리면 Gemini를 부르지 않고 429와 안내 문장으로 답한다(ADR 0079). */
class ConversationQuotaTest {

    private static final String MESSAGE = "오늘 AI 대화를 20번 모두 사용했어요. 내일 다시 시도해주세요.";

    private final GeminiChatClient gemini = mock(GeminiChatClient.class);
    private final ConversationSessionStore sessions = new ConversationSessionStore();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AiUsageLimits limits = mock(AiUsageLimits.class);
    private ConversationStreams streams;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        User user = mock(User.class);
        when(user.getId()).thenReturn(1L);
        TripRepository trips = mock(TripRepository.class);
        when(trips.findById(10L)).thenReturn(Optional.of(new Trip(user, "여행", null, null)));
        CurrentUserService users = mock(CurrentUserService.class);
        when(users.resolve(any())).thenReturn(user);
        ConversationService service = new ConversationService(gemini, mock(ConversationToolExecutor.class),
                mock(ApiCallLogService.class));
        streams = new ConversationStreams(service, meters, 3, 256);
        mvc = MockMvcBuilders.standaloneSetup(new ConversationController(users, sessions, service,
                        mock(TripPlaceRepository.class), trips, mock(ItineraryRepository.class), streams, limits))
                .setControllerAdvice(new QuotaExceededHandler())
                .build();
        sessions.create("s", 1L, 10L, 100L, null, null);
        doThrow(new QuotaExceededException(MESSAGE)).when(limits).consumeChatTurn(1L);
    }

    @AfterEach
    void close() {
        streams.shutdown();
        meters.close();
    }

    @Test
    void 하루_상한을_넘으면_429와_안내_문장으로_답하고_Gemini를_부르지_않는다() throws Exception {
        mvc.perform(post("/api/conversations/s/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"찾아줘\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(MESSAGE));

        verifyNoInteractions(gemini);
    }

    @Test
    void 스트림도_열기_전에_429_본문으로_답한다() throws Exception {
        mvc.perform(post("/api/conversations/s/messages/stream").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"찾아줘\"}"))
                .andExpect(request().asyncNotStarted())
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(MESSAGE));

        verifyNoInteractions(gemini);
    }

    @Test
    void 세션_턴_상한에_닿은_요청은_하루_횟수를_쓰지_않는다() throws Exception {
        ConversationState full = sessions.create("full", 1L, 10L, 100L, null, null);
        for (int i = 0; i < 10; i++) {
            full.incrementTurnCount();
        }

        mvc.perform(post("/api/conversations/full/messages").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"찾아줘\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turnLimitReached").value(true));

        verify(limits, never()).consumeChatTurn(1L);
    }

    @Test
    void 도구_뒤_두번째_호출_몫이_없으면_부르지_않고_대체_문장으로_답한다() {
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.tryReserveExtra(1)).thenReturn(true, false);
        ConversationToolExecutor tools = mock(ConversationToolExecutor.class);
        ApiCallLogService logs = mock(ApiCallLogService.class);
        ConversationService service = new ConversationService(gemini, tools, logs, budget);
        GeminiChatClient.FunctionCall call = new GeminiChatClient.FunctionCall("find_alternatives", Map.of(), "sig");
        when(gemini.sendMessage(any(), any(), any())).thenReturn(new GeminiChatClient.ChatResult(call, null));
        when(tools.execute(any(), any(), any(), any()))
                .thenReturn(new ConversationToolExecutor.ToolExecutionResult(List.of(), Map.of()));
        ConversationState state = sessions.create("t", 1L, 10L, 100L, null, null);

        ConversationService.TurnResult result = service.sendMessage(mock(User.class), state, "찾아줘");

        assertThat(result.reply()).isEqualTo("지금 답변을 가져오지 못했어요, 다시 시도해주세요.");
        verify(gemini, never()).sendFunctionResult(any(), any(), any(), any(), any());
        // 실제로 부른 첫 호출만 기록한다.
        verify(logs, times(1)).record(eq("gemini"), eq("conversation-turn"), isNull(), anyLong(), eq(true),
                isNull(), isNull(), isNull(), isNull());
    }

    @Test
    void 첫_호출_몫이_없으면_부르지도_턴을_세지도_않는다() {
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.tryReserveExtra(1)).thenReturn(false);
        ApiCallLogService logs = mock(ApiCallLogService.class);
        ConversationService service = new ConversationService(gemini, mock(ConversationToolExecutor.class), logs, budget);
        ConversationState state = sessions.create("u", 1L, 10L, 100L, null, null);

        ConversationService.TurnResult result = service.sendMessage(mock(User.class), state, "찾아줘");

        assertThat(result.reply()).isEqualTo("지금 답변을 가져오지 못했어요, 다시 시도해주세요.");
        assertThat(state.getTurnCount()).isZero();
        verifyNoInteractions(gemini, logs);
    }

    @Test
    void 첫_호출_몫이_없어_부르지_못하면_받을_때_깎은_사용자_횟수를_돌려준다() {
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.tryReserveExtra(1)).thenReturn(false);
        com.trova.backend.service.AiUsageLimits limits = mock(com.trova.backend.service.AiUsageLimits.class);
        ConversationService service = new ConversationService(gemini, mock(ConversationToolExecutor.class),
                mock(ApiCallLogService.class), budget, limits);
        ConversationState state = sessions.create("u", 1L, 10L, 100L, null, null);
        User user = mock(User.class);
        when(user.getId()).thenReturn(42L);

        service.sendMessage(user, state, "찾아줘");

        verify(limits).refundChatTurn(42L);
        verifyNoInteractions(gemini);
    }
}

package com.trova.backend.conversation;

import com.trova.backend.entity.User;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.recommendation.AlternativeCandidate;
import com.trova.backend.service.AiTextSanitizer;
import com.trova.backend.service.AiUsageLimits;
import com.trova.backend.service.ApiCallLogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 대화형 비서 한 턴을 오케스트레이션한다: 턴 상한 확인 → Gemini 호출 → functionCall이면
 * 도구 실행 후 결과를 반영해 재호출 → 히스토리/턴수/보여준 후보 id 갱신 → 호출 로그 기록.
 *
 * v1은 한 턴에 도구 호출을 하나만 지원한다(체이닝 없음) — 도구 실행 후 Gemini의 두 번째
 * 응답이 또 다른 functionCall이면(=text가 null) 실패로 간주해 폴백 문구로 응답한다.
 */
@Service
public class ConversationService {

    private static final int MAX_TURNS = 10;
    private static final String FALLBACK_REPLY = "지금 답변을 가져오지 못했어요, 다시 시도해주세요.";

    private static final GeminiChatClient.ChatResult NOT_CALLED = new GeminiChatClient.ChatResult(null, null);

    private final GeminiChatClient geminiChatClient;
    private final ConversationToolExecutor toolExecutor;
    private final ApiCallLogService apiCallLogService;
    // 서버 전체 하루 몫(ADR 0079). 대화는 부가 기능이다. null이면 세지 않는다(단위 테스트).
    private final GeminiDailyBudget budget;
    // 서버 몫이 없어 Gemini를 부르지 않은 턴은 사용자 하루 횟수를 돌려준다. null이면 돌려주지 않는다(단위 테스트).
    private final AiUsageLimits usageLimits;

    ConversationService(
            GeminiChatClient geminiChatClient,
            ConversationToolExecutor toolExecutor,
            ApiCallLogService apiCallLogService
    ) {
        this(geminiChatClient, toolExecutor, apiCallLogService, null, null);
    }

    ConversationService(
            GeminiChatClient geminiChatClient,
            ConversationToolExecutor toolExecutor,
            ApiCallLogService apiCallLogService,
            GeminiDailyBudget budget
    ) {
        this(geminiChatClient, toolExecutor, apiCallLogService, budget, null);
    }

    @Autowired
    public ConversationService(
            GeminiChatClient geminiChatClient,
            ConversationToolExecutor toolExecutor,
            ApiCallLogService apiCallLogService,
            GeminiDailyBudget budget,
            AiUsageLimits usageLimits
    ) {
        this.usageLimits = usageLimits;
        this.geminiChatClient = geminiChatClient;
        this.toolExecutor = toolExecutor;
        this.apiCallLogService = apiCallLogService;
        this.budget = budget;
    }

    /** 이 세션이 턴 상한에 닿았는지. 닿았으면 Gemini를 부르지 않으므로 하루 횟수도 쓰지 않는다. */
    public static boolean turnLimitReached(ConversationState state) {
        return state.getTurnCount() >= MAX_TURNS;
    }

    private boolean reserveCall() {
        return budget == null || budget.tryReserveExtra(1);
    }

    public record TurnResult(String reply, List<AlternativeCandidate> candidates, int turnCount, boolean turnLimitReached) {
    }

    public TurnResult sendMessage(User user, ConversationState state, String message) {
        return sendMessage(user, state, message, null);
    }

    /** 콜백은 도구 직후, Gemini 2차 호출 전에 실행된다. 전송 계층이 카드 전송 성공 여부를 반환한다. null은 기존 POST 경로다. */
    public TurnResult sendMessage(User user, ConversationState state, String message,
                                  Predicate<List<AlternativeCandidate>> onCards) {
        boolean acquired;
        try {
            acquired = state.turnLock().tryLock(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "대화 대기 중 중단", interrupted);
        }
        if (!acquired) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "대화 세션 대기 시간 초과");
        try {
            return processTurn(user, state, message, onCards);
        } finally {
            state.turnLock().unlock();
        }
    }

    private TurnResult processTurn(User user, ConversationState state, String message,
                                  Predicate<List<AlternativeCandidate>> onCards) {
        if (turnLimitReached(state)) {
            return new TurnResult(null, null, state.getTurnCount(), true);
        }

        List<GeminiChatClient.ToolDeclaration> tools = toolsFor(state);
        if (!reserveCall()) {
            // 받기 전에 몫을 확인했지만 그 사이 다른 요청이 마지막 몫을 썼다. 부르지 않았으니 기록도 턴도 남기지 않고
            // 받을 때 깎은 사용자 하루 횟수도 돌려준다.
            if (usageLimits != null) {
                usageLimits.refundChatTurn(user.getId());
            }
            return new TurnResult(FALLBACK_REPLY, null, state.getTurnCount(), false);
        }
        long firstStart = System.currentTimeMillis();
        GeminiChatClient.ChatResult first = geminiChatClient.sendMessage(state.getHistory(), message, tools);
        long firstLatency = System.currentTimeMillis() - firstStart;

        String reply;
        List<AlternativeCandidate> candidates = null;
        List<AlternativeCandidate> shownCandidates = null;

        if (first.functionCall() != null) {
            // sendMessage와 sendFunctionResult는 각각 별도의 Gemini generateContent
            // 호출이라 각각 따로 기록한다 — 그 사이의 도구 실행 시간은 어느 쪽
            // 지연시간에도 포함시키지 않는다.
            apiCallLogService.record(
                    "gemini", "conversation-turn", null, firstLatency, true, null, null, null, null);

            ConversationToolExecutor.ToolExecutionResult toolResult = toolExecutor.execute(user, state, first.functionCall(), message);

            if (toolResult.candidates() != null && onCards != null && onCards.test(toolResult.candidates())) {
                shownCandidates = toolResult.candidates();
            }
            boolean reserved = reserveCall();
            long secondStart = System.currentTimeMillis();
            GeminiChatClient.ChatResult second = reserved
                    ? geminiChatClient.sendFunctionResult(
                            state.getHistory(), message, first.functionCall(), toolResult.responseForGemini(), tools)
                    : NOT_CALLED;
            long secondLatency = System.currentTimeMillis() - secondStart;
            boolean success = second.text() != null;
            if (reserved) {
                apiCallLogService.record(
                        "gemini", "conversation-turn", null, secondLatency,
                        success, success ? null : "generation failed", null, null, null);
            }
            if (success) {
                reply = second.text();
                candidates = toolResult.candidates();
                if (onCards == null) shownCandidates = candidates;
            } else {
                reply = FALLBACK_REPLY;
            }
        } else if (first.text() != null) {
            apiCallLogService.record(
                    "gemini", "conversation-turn", null, firstLatency,
                    true, null, null, null, null);
            reply = first.text();
        } else {
            apiCallLogService.record(
                    "gemini", "conversation-turn", null, firstLatency,
                    false, "generation failed", null, null, null);
            reply = FALLBACK_REPLY;
        }

        state.appendTurn(ConversationState.ROLE_USER, message);
        // 지시문으로도 막지만 모델이 가끔 대시·글머리·따옴표를 섞어서 보내기 직전에 한 번 더 정리한다(#53).
        reply = AiTextSanitizer.clean(reply);
        state.appendTurn(ConversationState.ROLE_MODEL, reply);
        if (shownCandidates != null && !shownCandidates.isEmpty()) {
            // functionCall/functionResponse 왕복 자체는 히스토리에 남기지 않으므로,
            // 다음 턴에서 Gemini가 note_preference를 부를 수 있게 placeId를 텍스트
            // 턴으로 요약해 남긴다 — 없으면 "그거 좋다" 같은 후속 발화에서 Gemini가
            // 어떤 placeId를 가리키는지 알 방법이 없다.
            String summary = "표시한 후보: " + shownCandidates.stream()
                    .map(c -> c.placeId() + "=" + c.name())
                    .collect(java.util.stream.Collectors.joining(", "));
            state.appendTurn(ConversationState.ROLE_MODEL, summary);
        }
        state.incrementTurnCount();
        if (shownCandidates != null) {
            state.addShownCandidateIds(shownCandidates.stream().map(AlternativeCandidate::placeId).toList());
        }

        return new TurnResult(reply, candidates, state.getTurnCount(), false);
    }

    // 세션이 tripPlaceId(대안 찾기) 또는 day+gapBeforePlaceId(빈 시간 추천) 중 정확히
    // 하나로 시작되므로(ConversationController가 보장), 그에 맞는 조회 도구 하나만
    // 노출한다 — 관계없는 도구를 노출해 Gemini가 잘못된 컨텍스트로 호출할 여지를 없앤다.
    private List<GeminiChatClient.ToolDeclaration> toolsFor(ConversationState state) {
        GeminiChatClient.ToolDeclaration notePreference = new GeminiChatClient.ToolDeclaration(
                "note_preference",
                "사용자가 방금 대화에서 실제로 보여준 특정 후보 장소를 마음에 들어한다고 말하면 호출한다.",
                Map.of("placeId", new GeminiChatClient.ParamSchema("integer", "마음에 들어한 장소의 placeId")));

        if (state.getTripPlaceId() != null) {
            GeminiChatClient.ToolDeclaration findAlternatives = new GeminiChatClient.ToolDeclaration(
                    "find_alternatives",
                    "지금 보고 있는 여행 장소 근처의 대안 후보를 찾는다. 카테고리나 실내 여부로 필터링할 수 있다.",
                    Map.of(
                            "category", new GeminiChatClient.ParamSchema("string", "찾고 싶은 카테고리, 예: 카페"),
                            "indoor", new GeminiChatClient.ParamSchema("boolean", "실내 장소만 찾을지 여부")));
            return List.of(findAlternatives, notePreference);
        }
        GeminiChatClient.ToolDeclaration getGapRecommendations = new GeminiChatClient.ToolDeclaration(
                "get_gap_recommendations",
                "일정 중 비어있는 시간에 갈 만한 근처 장소를 찾는다. 인자가 필요 없다.",
                Map.of());
        return List.of(getGapRecommendations, notePreference);
    }
}

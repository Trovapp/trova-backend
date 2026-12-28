package com.trova.backend.service;

import com.trova.backend.entity.ApiCallLog;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.repository.ApiCallLogJdbcRepository;
import com.trova.backend.repository.ApiCallLogRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class ApiCallLogServiceTest {

    @Mock
    private ApiCallLogRepository apiCallLogRepository;

    @Mock
    private ApiCallLogJdbcRepository apiCallLogJdbcRepository;

    @Mock
    private ApiCallLogSeparateWriter separateWriter;

    private ApiCallLogService apiCallLogService;

    @BeforeEach
    void setUp() {
        apiCallLogService = new ApiCallLogService(apiCallLogRepository, apiCallLogJdbcRepository, new SimpleMeterRegistry(), separateWriter);
    }

    @Test
    void 파이썬이_보낸_Gemini_시도_수를_서버_하루_몫에_더한다() {
        GeminiDailyBudget budget = org.mockito.Mockito.mock(GeminiDailyBudget.class);
        ApiCallLogService service = new ApiCallLogService(apiCallLogRepository, apiCallLogJdbcRepository,
                new SimpleMeterRegistry(), separateWriter, budget);
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":1,"success":true,"attempts":3}
                TROVA_API_LOG:{"provider":"kakao","operation":"keyword_search","latencyMs":1,"success":true}
                TROVA_API_LOG:{"provider":"gemini","operation":"select","latencyMs":1,"success":false}
                """;

        service.recordFromStderr(stderr, 1L);

        verify(budget).recordAnalysis(4);
    }

    @Test
    void 부가_기능의_파이썬_기록은_잡아_둔_몫과_실제_시도_수의_차이를_맞추고_분석으로_세지_않는다() {
        GeminiDailyBudget budget = org.mockito.Mockito.mock(GeminiDailyBudget.class);
        ApiCallLogService service = new ApiCallLogService(apiCallLogRepository, apiCallLogJdbcRepository,
                new SimpleMeterRegistry(), separateWriter, budget);
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"generate_itinerary","latencyMs":1,"success":true,"attempts":2}
                """;

        service.recordExtraFromStderr(stderr, 1L, 1);
        // 기록이 없으면 부르지 못한 것이라 잡은 몫을 모두 돌려준다.
        service.recordExtraFromStderr("", 2L, 1);

        verify(budget).settleExtra(1, 2);
        verify(budget).settleExtra(1, 0);
        verify(budget, org.mockito.Mockito.never()).recordAnalysis(org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void 마커_줄_하나를_파싱해서_저장한다() {
        String stderr = """
                [extract_places] 진행 중...
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":842,"success":true,"promptTokens":1523,"responseTokens":89,"totalTokens":1612}
                """;

        apiCallLogService.recordFromStderr(stderr, 15L);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogRepository, times(1)).save(captor.capture());
        ApiCallLog saved = captor.getValue();
        assertThat(saved.getProvider()).isEqualTo("gemini");
        assertThat(saved.getOperation()).isEqualTo("extract_places.collect");
        assertThat(saved.getJobId()).isEqualTo(15L);
        assertThat(saved.getLatencyMs()).isEqualTo(842);
        assertThat(saved.isSuccess()).isTrue();
        assertThat(saved.getPromptTokens()).isEqualTo(1523);
        assertThat(saved.getResponseTokens()).isEqualTo(89);
        assertThat(saved.getTotalTokens()).isEqualTo(1612);
    }

    @Test
    void 시도_횟수와_재시도_대기는_따로_저장하고_없으면_null이다() {
        // #257: latencyMs는 대기를 포함한 전체라, 느린 영상인지 분당 한도 대기인지 waitedMs로 나눠 본다.
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":23400,"success":true,"attempts":3,"waitedMs":15000}
                TROVA_API_LOG:{"provider":"kakao","operation":"keyword_search","latencyMs":120,"success":true}
                """;

        apiCallLogService.recordFromStderr(stderr, 15L);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogRepository, times(2)).save(captor.capture());
        List<ApiCallLog> saved = captor.getAllValues();
        assertThat(saved.get(0).getAttempts()).isEqualTo(3);
        assertThat(saved.get(0).getWaitedMs()).isEqualTo(15000L);
        assertThat(saved.get(1).getAttempts()).isNull();
        assertThat(saved.get(1).getWaitedMs()).isNull();
    }

    @Test
    void 생각_캐시_영상_토큰을_저장하고_없으면_null이다() {
        // #317: Gemini 대기를 줄일 근거 — 생각 토큰이 많으면 응답이 늦고, 캐시가 되면 같은 영상 재처리가 줄어든다.
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.filter","latencyMs":4100,"success":true,"thoughtsTokens":812,"cachedTokens":6400,"videoTokens":7000}
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":3900,"success":true,"thoughtsTokens":null}
                """;

        apiCallLogService.recordFromStderr(stderr, 15L);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogRepository, times(2)).save(captor.capture());
        List<ApiCallLog> saved = captor.getAllValues();
        assertThat(saved.get(0).getThoughtsTokens()).isEqualTo(812);
        assertThat(saved.get(0).getCachedTokens()).isEqualTo(6400);
        assertThat(saved.get(0).getVideoTokens()).isEqualTo(7000);
        assertThat(saved.get(1).getThoughtsTokens()).isNull();
        assertThat(saved.get(1).getCachedTokens()).isNull();
        assertThat(saved.get(1).getVideoTokens()).isNull();
    }

    @Test
    void 마커_줄이_여러개면_각각_저장한다() {
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":800,"success":true}
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.filter","latencyMs":650,"success":true}
                """;

        apiCallLogService.recordFromStderr(stderr, 15L);

        verify(apiCallLogRepository, times(2)).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 마커_줄이_없으면_아무것도_저장하지_않는다() {
        String stderr = "[run_pipeline] 다운로드 중...\n[run_pipeline] 완료\n";

        apiCallLogService.recordFromStderr(stderr, 15L);

        verify(apiCallLogRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 마커_줄의_JSON이_깨졌으면_그_줄만_건너뛰고_나머지는_저장한다() {
        String stderr = """
                TROVA_API_LOG:{이건 JSON이 아님}
                TROVA_API_LOG:{"provider":"gemini","operation":"verify_places","latencyMs":500,"success":true}
                """;

        apiCallLogService.recordFromStderr(stderr, 15L);

        verify(apiCallLogRepository, times(1)).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 토큰_필드가_없으면_null로_저장한다_카카오_등() {
        String stderr = "TROVA_API_LOG:{\"provider\":\"kakao\",\"operation\":\"keyword_search\",\"latencyMs\":120,\"success\":true}\n";

        apiCallLogService.recordFromStderr(stderr, 15L);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogRepository).save(captor.capture());
        assertThat(captor.getValue().getPromptTokens()).isNull();
        assertThat(captor.getValue().getResponseTokens()).isNull();
        assertThat(captor.getValue().getTotalTokens()).isNull();
    }

    @Test
    void 실패_케이스는_에러메시지와_함께_저장한다() {
        String stderr = "TROVA_API_LOG:{\"provider\":\"gemini\",\"operation\":\"select_place_match\",\"latencyMs\":30000,\"success\":false,\"errorMessage\":\"Gemini API error 500\"}\n";

        apiCallLogService.recordFromStderr(stderr, 15L);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogRepository).save(captor.capture());
        assertThat(captor.getValue().isSuccess()).isFalse();
        assertThat(captor.getValue().getErrorMessage()).isEqualTo("Gemini API error 500");
    }

    @Test
    void record으로_직접_기록할_수도_있다() {
        apiCallLogService.record("kakao", "keyword_search", 15L, 120, true, null, null, null, null);

        verify(apiCallLogRepository, times(1)).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 묶음_기록은_같은_기록_N줄을_묶음_INSERT_한_번으로_남긴다() {
        apiCallLogService.recordBatch("gemini", "place-embedding-batch", 1500L, true, null, 18);

        ArgumentCaptor<ApiCallLog> captor = ArgumentCaptor.forClass(ApiCallLog.class);
        verify(apiCallLogJdbcRepository, times(1)).insertCopies(captor.capture(), eq(18));
        assertThat(captor.getValue().getOperation()).isEqualTo("place-embedding-batch");
        assertThat(captor.getValue().getLatencyMs()).isEqualTo(1500L);
        verify(apiCallLogRepository, never()).save(any());
    }

    @Test
    void 묶음_기록이_실패해도_예외를_던지지_않는다() {
        doThrow(new RuntimeException("DB 오류")).when(apiCallLogJdbcRepository).insertCopies(any(), anyInt());

        apiCallLogService.recordBatch("gemini", "place-embedding-batch", 1500L, true, null, 2);
    }

    @Test
    void 재시도한_횟수를_호출_지표와_따로_센다() {
        // 분석 품질 지표(T89): trova.api_call은 성공·실패만 보여 429·일시 오류 재시도가 안 보였다.
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ApiCallLogService service = new ApiCallLogService(apiCallLogRepository, apiCallLogJdbcRepository, registry, separateWriter);
        String stderr = """
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.collect","latencyMs":9000,"success":true,"attempts":3,"waitedMs":6000}
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.filter","latencyMs":800,"success":true,"attempts":1,"waitedMs":0}
                TROVA_API_LOG:{"provider":"gemini","operation":"extract_places.filter","latencyMs":800,"success":true}
                """;

        service.recordFromStderr(stderr, 1L);

        assertThat(registry.get("trova.api_call.retries")
                .tags("provider", "gemini", "operation", "extract_places.collect").counter().count()).isEqualTo(2.0);
        assertThat(registry.find("trova.api_call.retries").tag("operation", "extract_places.filter").counter()).isNull();
    }
}

package com.trova.backend.service;

import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.pipeline.AnalysisQualityMetrics;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.pipeline.PipelineStageMetrics;
import com.trova.backend.pipeline.PlaceSelectionRunner;
import com.trova.backend.pipeline.PlaceVerificationRunner;
import com.trova.backend.queue.QueueWaitMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 서버 하루 몫을 다 썼으면 영상을 받기 전에 멈추고 작업이 안내 문장과 함께 실패하는지(ADR 0079). */
class PlaceExtractionQuotaTest {

    @Test
    void 분석_몫이_없으면_영상을_받기_전에_실패하고_AI_한도_문장을_남긴다() {
        ProcessingJobLifecycleService lifecycle = mock(ProcessingJobLifecycleService.class);
        PipelineRunner pipelineRunner = mock(PipelineRunner.class);
        KakaoGeocodingService kakao = mock(KakaoGeocodingService.class);
        GeminiDailyBudget budget = mock(GeminiDailyBudget.class);
        when(budget.analysisHasRoom()).thenReturn(false);
        when(lifecycle.startAnalysisWithMetadata(1L)).thenReturn(
                new ProcessingJobLifecycleService.AnalysisStart("https://youtu.be/q", LocalDateTime.of(2026, 12, 28, 0, 0)));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PlaceExtractionService service = new PlaceExtractionService(lifecycle, pipelineRunner, kakao,
                mock(PlaceSelectionRunner.class), mock(PlaceVerificationRunner.class), new FoundPlaceNameStore(),
                mock(AutoDraftService.class), Runnable::run, new PipelineStageMetrics(registry), mock(QueueWaitMetrics.class),
                null, new AnalysisQualityMetrics(registry), budget);

        service.process(1L);

        verifyNoInteractions(pipelineRunner, kakao);
        verify(lifecycle).markAnalysisFailed(1L, ProcessingJob.AI_QUOTA_MESSAGE);
        verify(lifecycle, never()).completeAnalysis(anyLong(), any(), any(), any());
    }
}

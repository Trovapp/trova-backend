package com.trova.backend.service;

import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.pipeline.AnalysisQualityMetrics;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.pipeline.PipelineException;
import com.trova.backend.pipeline.PipelineOutput;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.pipeline.PipelineStageMetrics;
import com.trova.backend.pipeline.PlaceSelectionRunner;
import com.trova.backend.pipeline.PlaceVerificationRunner;
import com.trova.backend.queue.QueueWaitMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 분석이 끝날 때마다 품질 지표(T89)를 한 번 남기고, 기존 저장·실패 처리는 그대로인지. */
@ExtendWith(MockitoExtension.class)
class PlaceExtractionQualityMetricsTest {

    @Mock
    private ProcessingJobLifecycleService lifecycleService;
    @Mock
    private PipelineRunner pipelineRunner;
    @Mock
    private KakaoGeocodingService kakaoGeocodingService;
    @Mock
    private AutoDraftService autoDraftService;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private PlaceExtractionService service;

    @BeforeEach
    void setUp() {
        service = new PlaceExtractionService(lifecycleService, pipelineRunner, kakaoGeocodingService,
                mock(PlaceSelectionRunner.class), mock(PlaceVerificationRunner.class), new FoundPlaceNameStore(),
                autoDraftService, Runnable::run, new PipelineStageMetrics(registry), mock(QueueWaitMetrics.class),
                new AnalysisQualityMetrics(registry));
        lenient().when(lifecycleService.completeAnalysis(any(), any(), any(), any())).thenReturn(true);
    }

    private void startsWith(Long jobId, String url) {
        when(lifecycleService.startAnalysisWithMetadata(jobId))
                .thenReturn(new ProcessingJobLifecycleService.AnalysisStart(url, LocalDateTime.of(2026, 12, 14, 0, 0)));
    }

    private double result(String platform, String outcome) {
        return registry.get("trova.analysis.result").tags("platform", platform, "outcome", outcome).counter().count();
    }

    @Test
    void 장소를_저장하면_결과와_장소_수와_빠진_후보와_이름_불일치를_남긴다() {
        Long jobId = 1L;
        startsWith(jobId, "https://youtu.be/a");
        List<ExtractedPlace> places = List.of(
                new ExtractedPlace("목포 구름토스트", "목포", "restaurant", 0.9, null, null, null),
                new ExtractedPlace("해운대", "부산", "attraction", 0.9, null, null, null));
        when(pipelineRunner.run(eq("https://youtu.be/a"), eq(jobId), any()))
                .thenReturn(new PipelineOutput("t", places, Map.of(), Map.of(), 5));
        when(kakaoGeocodingService.searchCandidates(eq(List.of("목포 구름토스트")), any(), any(), anyLong()))
                .thenReturn(new GeocodingResult(34.8, 126.4, "이삭토스트 목포신흥점", null, null, null, null, null, null));
        when(kakaoGeocodingService.searchCandidates(eq(List.of("해운대")), any(), any(), anyLong()))
                .thenReturn(new GeocodingResult(35.1, 129.1, "해운대해수욕장", null, null, null, null, null, null));

        service.process(jobId);

        verify(lifecycleService).completeAnalysis(eq(jobId), eq(places), any(), any());
        assertThat(result("youtube", "places")).isEqualTo(1.0);
        assertThat(registry.get("trova.analysis.places").tag("platform", "youtube").summary().totalAmount()).isEqualTo(2.0);
        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "youtube").summary().totalAmount())
                .isEqualTo(3.0);
        assertThat(registry.get("trova.geocode.name_mismatch").tag("platform", "youtube").counter().count()).isEqualTo(1.0);
    }

    @Test
    void 후보는_있었는데_장소가_0곳이면_모두_빠짐으로_남기고_실패_처리는_그대로다() {
        Long jobId = 2L;
        startsWith(jobId, "https://www.instagram.com/reel/b/");
        when(pipelineRunner.run(any(), eq(jobId), any()))
                .thenReturn(new PipelineOutput("t", List.of(), Map.of(), Map.of(), 4));

        service.process(jobId);

        verify(lifecycleService).markAnalysisFailed(jobId, ProcessingJob.NO_PLACES_MESSAGE);
        assertThat(result("instagram", "zero_all_dropped")).isEqualTo(1.0);
        assertThat(result("instagram", "zero_no_candidate")).isZero();
        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "instagram").summary().totalAmount())
                .isEqualTo(4.0);
    }

    @Test
    void 일차_후보가_없어_0곳이면_후보_없음으로_남긴다() {
        Long jobId = 3L;
        startsWith(jobId, "https://www.instagram.com/reel/c/");
        when(pipelineRunner.run(any(), eq(jobId), any()))
                .thenReturn(new PipelineOutput("t", List.of(), Map.of(), Map.of(), 0));

        service.process(jobId);

        assertThat(result("instagram", "zero_no_candidate")).isEqualTo(1.0);
    }

    @Test
    void 장소_영상이_아니라는_판정은_실패_문구를_그대로_두고_장소_아님으로_남긴다() {
        Long jobId = 4L;
        startsWith(jobId, "https://www.instagram.com/reel/d/");
        when(pipelineRunner.run(any(), eq(jobId), any())).thenThrow(new PipelineException(
                "파이프라인 실행 실패(exit=1): NOT_PLACE_CONTENT 장소를 소개하는 콘텐츠가 아님 (후보 1개)"));

        service.process(jobId);

        verify(lifecycleService).markAnalysisFailed(jobId, ProcessingJob.NOT_PLACE_CONTENT_MESSAGE);
        assertThat(result("instagram", "zero_not_travel")).isEqualTo(1.0);
        assertThat(registry.get("trova.analysis.places").tag("platform", "instagram").summary().count()).isEqualTo(1);
    }

    @Test
    void 시간_초과는_실패_문구를_그대로_두고_시간_초과로_남긴다() {
        Long jobId = 5L;
        startsWith(jobId, "https://youtu.be/e");
        when(pipelineRunner.run(any(), eq(jobId), any())).thenThrow(new PipelineException(
                "파이프라인 실행 시간 초과: https://youtu.be/e", PipelineException.Source.TIMEOUT));

        service.process(jobId);

        verify(lifecycleService).markAnalysisFailed(jobId, "파이프라인 실행 시간 초과: https://youtu.be/e");
        assertThat(result("youtube", "timeout")).isEqualTo(1.0);
        assertThat(registry.get("trova.analysis.places").tag("platform", "youtube").summary().count()).isZero();
    }

    @Test
    void 결과_저장을_건너뛴_작업은_품질_결과에_넣지_않는다() {
        Long jobId = 6L;
        startsWith(jobId, "https://youtu.be/f");
        when(pipelineRunner.run(any(), eq(jobId), any())).thenReturn(new PipelineOutput("t",
                List.of(new ExtractedPlace("해운대", "부산", "attraction", 0.9, null, null, null))));
        when(kakaoGeocodingService.searchCandidates(any(), any(), any(), anyLong()))
                .thenReturn(GeocodingResult.coordinatesOnly(35.1, 129.1));
        when(lifecycleService.completeAnalysis(any(), any(), any(), any())).thenReturn(false);

        service.process(jobId);

        assertThat(registry.find("trova.analysis.result").counters())
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
    }
}

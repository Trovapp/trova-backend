package com.trova.backend.service;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.User;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.pipeline.PipelineOutput;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.queue.QueuePath;
import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.repository.VideoAnalysisResultRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ANALYSIS_REUSE_ENABLED=false면 예전처럼 작업마다 분석하고 결과도 남기지 않는다(#601, ADR 0067). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:analysis-reuse-off;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "app.analysis-reuse.enabled=false"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AnalysisReuseDisabledIntegrationTest {

    @MockitoBean
    private PipelineRunner pipelineRunner;
    @MockitoBean
    private KakaoGeocodingService kakaoGeocodingService;
    @MockitoBean
    private ShareJobQueue shareJobQueue;
    @MockitoBean
    private AutoDraftService autoDraftService;

    @Autowired
    private PlaceExtractionService placeExtractionService;
    @Autowired
    private ProcessingJobRepository processingJobRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private VideoAnalysisResultRepository videoAnalysisResultRepository;

    @Test
    void 재사용을_끄면_같은_영상도_작업마다_분석한다() {
        String url = "https://www.youtube.com/shorts/reuseOff1";
        when(pipelineRunner.run(anyString(), anyLong(), any())).thenReturn(new PipelineOutput("제목",
                List.of(new ExtractedPlace("해운대", "부산", "attraction", 0.95, 1, 1, List.of("해운대")))));
        when(kakaoGeocodingService.searchCandidates(any(), any(), any(), anyLong()))
                .thenReturn(new GeocodingResult(35.1, 129.0, "해운대", null, null, null, null, null, List.of()));

        ProcessingJob first = processingJobRepository.save(new ProcessingJob(
                userRepository.save(new User("google", "reuse-off-1", "끄기1", null)), url, SourcePlatform.YOUTUBE));
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);
        ProcessingJob second = processingJobRepository.save(new ProcessingJob(
                userRepository.save(new User("google", "reuse-off-2", "끄기2", null)), url, SourcePlatform.YOUTUBE));
        placeExtractionService.processNow(second.getId(), QueuePath.KAFKA);

        verify(pipelineRunner, times(2)).run(anyString(), anyLong(), any());
        assertThat(processingJobRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(processingJobRepository.findById(second.getId()).orElseThrow().getReusedFromJobId()).isNull();
        assertThat(videoAnalysisResultRepository.count()).isZero();
    }
}

package com.trova.backend.service;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.User;
import com.trova.backend.entity.VideoAnalysisResult;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.pipeline.PipelineException;
import com.trova.backend.pipeline.PipelineOutput;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.queue.QueuePath;
import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.repository.VideoAnalysisResultRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 다른 사용자가 같은 영상을 공유하면 AI 분석은 한 번만(#601, ADR 0067). 실제 DB와 실제 작업 생명주기로 확인하고,
 * 외부 호출(파이썬·Gemini 파이프라인, 카카오)과 대기열·자동 초안만 모의한다. 커밋 경계를 보려고 클래스 트랜잭션은 쓰지 않는다.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:shared-video-reuse;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SharedVideoAnalysisReuseIntegrationTest {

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
    private SavedPlaceRepository savedPlaceRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private VideoAnalysisResultRepository videoAnalysisResultRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MeterRegistry meterRegistry;

    private static final ExtractedPlace HAEUNDAE = new ExtractedPlace(
            "해운대", "부산", "attraction", 0.95, 1, 1, List.of("해운대"), null, List.of("일몰이 예쁨"));
    private static final ExtractedPlace GAMCHEON = new ExtractedPlace(
            "감천문화마을", "부산", "attraction", 0.9, 1, 2, List.of("감천문화마을"), null, List.of());

    private String videoUrl;

    @BeforeEach
    void setUp() {
        reset(pipelineRunner, kakaoGeocodingService, shareJobQueue, autoDraftService);
        // 테스트마다 다른 영상 — 결과 표와 진행 중 표가 테스트 사이에 섞이지 않게.
        videoUrl = "https://www.youtube.com/shorts/v" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        when(kakaoGeocodingService.searchCandidates(any(), any(), any(), anyLong())).thenAnswer(inv -> {
            List<String> names = inv.getArgument(0);
            String name = names.get(0);
            double lat = name.equals("해운대") ? 35.1587 : 35.0975;
            return new GeocodingResult(lat, 129.0, name, "051-000-0000", "부산 주소", "부산 도로명", "여행 > 관광", "http://place", List.of());
        });
    }

    private User user(String nickname) {
        return userRepository.save(new User("google", "reuse-" + UUID.randomUUID(), nickname, null));
    }

    private ProcessingJob newJob(User user) {
        return processingJobRepository.save(new ProcessingJob(user, videoUrl, SourcePlatform.YOUTUBE));
    }

    private void pipelineReturnsPlaces() {
        when(pipelineRunner.run(eq(videoUrl), anyLong(), any()))
                .thenReturn(new PipelineOutput("부산 여행 브이로그", List.of(HAEUNDAE, GAMCHEON)));
    }

    private ProcessingJob reload(ProcessingJob job) {
        return processingJobRepository.findById(job.getId()).orElseThrow();
    }

    private List<SavedPlace> placesOf(ProcessingJob job) {
        return savedPlaceRepository.findByProcessingJob(reload(job));
    }

    private double reusedCount() {
        return meterRegistry.counter("trova.analysis.reuse", "kind", "reused").count();
    }

    @Test
    void 두_명이_같은_영상을_동시에_공유하면_분석은_한_번만_돌고_둘_다_결과를_받는다() throws Exception {
        ProcessingJob first = newJob(user("첫사용자"));
        ProcessingJob second = newJob(user("둘째사용자"));
        CountDownLatch analysisStarted = new CountDownLatch(1);
        CountDownLatch finishAnalysis = new CountDownLatch(1);
        when(pipelineRunner.run(eq(videoUrl), anyLong(), any())).thenAnswer(inv -> {
            analysisStarted.countDown();
            assertThat(finishAnalysis.await(10, TimeUnit.SECONDS)).isTrue();
            return new PipelineOutput("부산 여행 브이로그", List.of(HAEUNDAE, GAMCHEON));
        });

        CompletableFuture<Void> leader = CompletableFuture.runAsync(
                () -> placeExtractionService.processNow(first.getId(), QueuePath.KAFKA));
        assertThat(analysisStarted.await(10, TimeUnit.SECONDS)).isTrue();

        // 진행 중 합류: 분석 슬롯을 잡지 않고 바로 돌아오며, 진행 목록에는 처리 중으로 보인다.
        placeExtractionService.processNow(second.getId(), QueuePath.KAFKA);
        assertThat(reload(second).getStatus()).isEqualTo(JobStatus.PROCESSING);
        verify(shareJobQueue, never()).enqueue(second.getId());

        finishAnalysis.countDown();
        leader.get(10, TimeUnit.SECONDS);
        // 원본이 끝나면 기다리던 작업을 대기열에 다시 넣는다.
        verify(shareJobQueue).enqueue(second.getId());

        double reusedBefore = reusedCount();
        placeExtractionService.processNow(second.getId(), QueuePath.KAFKA);

        verify(pipelineRunner, times(1)).run(anyString(), anyLong(), any());
        assertThat(reload(first).getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(reload(first).getReusedFromJobId()).isNull();
        ProcessingJob secondDone = reload(second);
        assertThat(secondDone.getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(secondDone.getReusedFromJobId()).isEqualTo(first.getId());
        assertThat(placesOf(second)).extracting(SavedPlace::getPlaceName).containsExactlyInAnyOrder("해운대", "감천문화마을");
        // 각자 초안이 생긴다 — 자동 초안은 작업마다 시작한다.
        verify(autoDraftService).startFor(first.getId());
        verify(autoDraftService).startFor(second.getId());
        assertThat(reusedCount()).isEqualTo(reusedBefore + 1);
    }

    @Test
    void 최근에_성공한_같은_영상_결과가_있으면_AI를_부르지_않고_재사용한다() {
        pipelineReturnsPlaces();
        ProcessingJob first = newJob(user("첫사용자"));
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);
        clearInvocations(pipelineRunner, kakaoGeocodingService);

        ProcessingJob later = newJob(user("나중사용자"));
        placeExtractionService.processNow(later.getId(), QueuePath.KAFKA);

        verify(pipelineRunner, never()).run(anyString(), anyLong(), any());
        verify(kakaoGeocodingService, never()).searchCandidates(any(), any(), any(), anyLong());
        ProcessingJob done = reload(later);
        assertThat(done.getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(done.getAnalysisStatus()).isEqualTo(JobStatus.DONE);
        assertThat(done.getReusedFromJobId()).isEqualTo(first.getId());
        assertThat(done.getTitle()).isEqualTo("부산 여행 브이로그");
        List<SavedPlace> places = placesOf(later);
        assertThat(places).hasSize(2);
        SavedPlace haeundae = places.stream().filter(p -> p.getPlaceName().equals("해운대")).findFirst().orElseThrow();
        assertThat(haeundae.getLatitude()).isEqualTo(35.1587);
        assertThat(haeundae.getVideoNotes()).containsExactly("일몰이 예쁨");
        assertThat(haeundae.getDayNumber()).isEqualTo(1);
        verify(autoDraftService).startFor(later.getId());
    }

    @Test
    void 재사용_기간이_지난_결과는_쓰지_않고_새로_분석한다() {
        pipelineReturnsPlaces();
        ProcessingJob first = newJob(user("첫사용자"));
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);
        jdbcTemplate.update("update video_analysis_results set created_at = ? where source_job_id = ?",
                LocalDateTime.now().minusDays(7).minusMinutes(1), first.getId());

        ProcessingJob later = newJob(user("나중사용자"));
        placeExtractionService.processNow(later.getId(), QueuePath.KAFKA);

        verify(pipelineRunner, times(2)).run(anyString(), anyLong(), any());
        assertThat(reload(later).getReusedFromJobId()).isNull();
    }

    @Test
    void 실패한_분석_결과는_재사용하지_않는다() {
        ProcessingJob first = newJob(user("첫사용자"));
        when(pipelineRunner.run(eq(videoUrl), eq(first.getId()), any())).thenThrow(new PipelineException("gemini 503"));
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);
        assertThat(reload(first).getStatus()).isEqualTo(JobStatus.FAILED);

        // 장소 0곳(NO_PLACES)도 실패라 남기지 않는다.
        ProcessingJob noPlaces = newJob(user("둘째사용자"));
        when(pipelineRunner.run(eq(videoUrl), eq(noPlaces.getId()), any())).thenReturn(new PipelineOutput("제목", List.of()));
        placeExtractionService.processNow(noPlaces.getId(), QueuePath.KAFKA);
        assertThat(reload(noPlaces).getStatus()).isEqualTo(JobStatus.FAILED);

        ProcessingJob later = newJob(user("나중사용자"));
        when(pipelineRunner.run(eq(videoUrl), eq(later.getId()), any()))
                .thenReturn(new PipelineOutput("부산 여행 브이로그", List.of(HAEUNDAE)));
        placeExtractionService.processNow(later.getId(), QueuePath.KAFKA);

        verify(pipelineRunner).run(eq(videoUrl), eq(later.getId()), any());
        assertThat(reload(later).getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(reload(later).getReusedFromJobId()).isNull();
    }

    @Test
    void 원본_분석이_실패하면_기다리던_작업은_실패로_끝나지_않고_직접_분석한다() throws Exception {
        ProcessingJob first = newJob(user("첫사용자"));
        ProcessingJob waiting = newJob(user("기다린사용자"));
        CountDownLatch analysisStarted = new CountDownLatch(1);
        CountDownLatch failAnalysis = new CountDownLatch(1);
        when(pipelineRunner.run(eq(videoUrl), eq(first.getId()), any())).thenAnswer(inv -> {
            analysisStarted.countDown();
            assertThat(failAnalysis.await(10, TimeUnit.SECONDS)).isTrue();
            throw new PipelineException("파이프라인 시간 초과");
        });
        when(pipelineRunner.run(eq(videoUrl), eq(waiting.getId()), any()))
                .thenReturn(new PipelineOutput("부산 여행 브이로그", List.of(HAEUNDAE)));

        CompletableFuture<Void> leader = CompletableFuture.runAsync(
                () -> placeExtractionService.processNow(first.getId(), QueuePath.KAFKA));
        assertThat(analysisStarted.await(10, TimeUnit.SECONDS)).isTrue();
        placeExtractionService.processNow(waiting.getId(), QueuePath.KAFKA);
        assertThat(reload(waiting).getStatus()).isEqualTo(JobStatus.PROCESSING);

        failAnalysis.countDown();
        leader.get(10, TimeUnit.SECONDS);
        assertThat(reload(first).getStatus()).isEqualTo(JobStatus.FAILED);
        verify(shareJobQueue).enqueue(waiting.getId());

        placeExtractionService.processNow(waiting.getId(), QueuePath.KAFKA);

        verify(pipelineRunner).run(eq(videoUrl), eq(waiting.getId()), any());
        ProcessingJob done = reload(waiting);
        assertThat(done.getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(done.getReusedFromJobId()).isNull();
        assertThat(placesOf(waiting)).extracting(SavedPlace::getPlaceName).containsExactly("해운대");
    }

    @Test
    void 다른_사용자의_메모_수정_이름은_넘어가지_않고_영상에서_뽑은_정보만_재사용한다() {
        pipelineReturnsPlaces();
        User owner = user("원본주인닉네임");
        ProcessingJob first = newJob(owner);
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);
        // 원본 사용자가 자기 장소의 위치를 직접 바로잡고(이름·좌표·전화), 일정 순서도 바꿨다 — 개인 데이터다.
        SavedPlace ownersPlace = placesOf(first).stream()
                .filter(p -> p.getPlaceName().equals("해운대")).findFirst().orElseThrow();
        ownersPlace.relocateTo("원본주인이고친가게", 37.0, 127.0, "원본주인 비밀 주소", "010-1234-5678", "g-secret");
        ownersPlace.assignToDay(3, 9);
        savedPlaceRepository.save(ownersPlace);

        User other = user("다른사용자");
        ProcessingJob later = newJob(other);
        placeExtractionService.processNow(later.getId(), QueuePath.KAFKA);

        List<SavedPlace> places = placesOf(later);
        assertThat(places).extracting(SavedPlace::getPlaceName).containsExactlyInAnyOrder("해운대", "감천문화마을");
        assertThat(places).allSatisfy(p -> {
            assertThat(p.getUser().getId()).isEqualTo(other.getId());
            assertThat(p.getRelocatedFromName()).isNull();
            assertThat(p.getPhone()).isNotEqualTo("010-1234-5678");
            assertThat(p.getAddress()).isNotEqualTo("원본주인 비밀 주소");
        });
        SavedPlace haeundae = places.stream().filter(p -> p.getPlaceName().equals("해운대")).findFirst().orElseThrow();
        assertThat(haeundae.getLatitude()).isEqualTo(35.1587);
        assertThat(haeundae.getDayNumber()).isEqualTo(1);
        assertThat(haeundae.getOrderInDay()).isEqualTo(1);
        // 남긴 결과 자체에도 사용자를 가리키는 값이 없다.
        VideoAnalysisResult stored = videoAnalysisResultRepository.findAll().stream()
                .filter(r -> r.getSourceJobId().equals(first.getId())).findFirst().orElseThrow();
        assertThat(stored.getResultJson())
                .doesNotContain("원본주인닉네임", "원본주인이고친가게", "원본주인 비밀 주소", "010-1234-5678", "g-secret",
                        owner.getProviderUserId());
    }

    @Test
    void 다시_분석하기는_최근_결과가_있어도_새로_분석한다() {
        pipelineReturnsPlaces();
        ProcessingJob first = newJob(user("첫사용자"));
        placeExtractionService.processNow(first.getId(), QueuePath.KAFKA);

        ProcessingJob fresh = new ProcessingJob(user("다시분석"), videoUrl, SourcePlatform.YOUTUBE);
        fresh.requestFreshAnalysis();
        processingJobRepository.save(fresh);
        placeExtractionService.processNow(fresh.getId(), QueuePath.KAFKA);

        verify(pipelineRunner, times(2)).run(anyString(), anyLong(), any());
        assertThat(reload(fresh).getReusedFromJobId()).isNull();
    }
}

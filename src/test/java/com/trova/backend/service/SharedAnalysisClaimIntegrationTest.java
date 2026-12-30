package com.trova.backend.service;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.User;
import com.trova.backend.entity.VideoAnalysisClaim;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.pipeline.PipelineException;
import com.trova.backend.pipeline.PipelineOutput;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.queue.QueuePath;
import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.repository.VideoAnalysisClaimRepository;
import com.trova.backend.repository.VideoAnalysisResultRepository;
import com.trova.backend.repository.VideoAnalysisWaiterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 같은 영상의 대표·대기 줄을 DB에 둔다(#718, ADR 0083). 서버 두 대는 같은 DB를 쓰는 두 처리 경로로 흉내 낸다 —
 * 판단이 모두 DB 행과 토큰으로만 이뤄지므로, 같은 JVM 안에서도 서버가 다를 때와 같은 길을 탄다.
 * 정기 늘리기·청소는 테스트가 직접 부르려고 아주 길게 둔다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:shared-analysis-claim;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "app.analysis-claim.heartbeat-seconds=3600",
        "app.analysis-claim.sweep-seconds=3600"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SharedAnalysisClaimIntegrationTest {

    @MockitoBean
    private PipelineRunner pipelineRunner;
    @MockitoBean
    private KakaoGeocodingService kakaoGeocodingService;
    @MockitoBean
    private ShareJobQueue shareJobQueue;
    @MockitoBean
    private AutoDraftService autoDraftService;
    @MockitoSpyBean
    private AnalysisClaimStore claimStore;

    @Autowired
    private PlaceExtractionService placeExtractionService;
    @Autowired
    private AnalysisClaimService claimService;
    @Autowired
    private ProcessingJobRepository processingJobRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private VideoAnalysisClaimRepository claimRepository;
    @Autowired
    private VideoAnalysisWaiterRepository waiterRepository;
    @Autowired
    private VideoAnalysisResultRepository resultRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final ExtractedPlace HAEUNDAE = new ExtractedPlace(
            "해운대", "부산", "attraction", 0.95, 1, 1, List.of("해운대"), null, List.of());

    private String videoUrl;
    private String videoKey;

    @BeforeEach
    void setUp() {
        reset(pipelineRunner, kakaoGeocodingService, shareJobQueue, autoDraftService, claimStore);
        videoUrl = "https://www.youtube.com/shorts/c" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        videoKey = VideoKey.of(videoUrl);
        when(kakaoGeocodingService.searchCandidates(any(), any(), any(), anyLong())).thenReturn(
                new GeocodingResult(35.1587, 129.16, "해운대", null, "부산 주소", "부산 도로명", "여행", "http://place", List.of()));
    }

    private ProcessingJob newJob() {
        User user = userRepository.save(new User("google", "claim-" + UUID.randomUUID(), "사용자", null));
        return processingJobRepository.save(new ProcessingJob(user, videoUrl, SourcePlatform.YOUTUBE));
    }

    private ProcessingJob reload(ProcessingJob job) {
        return processingJobRepository.findById(job.getId()).orElseThrow();
    }

    private long resultRows() {
        return resultRepository.findAll().stream().filter(r -> r.getVideoKey().equals(videoKey)).count();
    }

    private void expireLease() {
        jdbcTemplate.update("update video_analysis_claims set lease_until = ? where video_key = ?",
                LocalDateTime.now().minusSeconds(1), videoKey);
    }

    /** 작업의 분석을 latch로 붙잡은 채 시작시키고, 분석이 시작될 때까지 기다린다. */
    private CompletableFuture<Void> startBlocked(ProcessingJob job, CountDownLatch release, Callable<PipelineOutput> result)
            throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        when(pipelineRunner.run(eq(videoUrl), eq(job.getId()), any())).thenAnswer(inv -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return result.call();
        });
        CompletableFuture<Void> future = CompletableFuture.runAsync(
                () -> placeExtractionService.processNow(job.getId(), QueuePath.KAFKA));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        return future;
    }

    @Test
    void 같은_영상은_대표가_하나고_같은_작업이_다시_오면_건너뛴다() {
        AnalysisClaimService.Result first = claimService.claim(videoKey, 1001L);
        AnalysisClaimService.Result second = claimService.claim(videoKey, 1002L);
        AnalysisClaimService.Result again = claimService.claim(videoKey, 1001L);

        assertThat(first.kind()).isEqualTo(AnalysisClaimStore.Kind.LEADER);
        assertThat(first.token()).isNotNull();
        assertThat(second.kind()).isEqualTo(AnalysisClaimStore.Kind.PARKED);
        assertThat(second.leaderJobId()).isEqualTo(1001L);
        assertThat(again.kind()).isEqualTo(AnalysisClaimStore.Kind.BUSY);
        assertThat(waiterRepository.findById(1002L)).isPresent();
        claimService.release(videoKey, 1001L, first.token(), null);
        verify(shareJobQueue).enqueue(1002L);
        assertThat(claimRepository.findById(videoKey)).isEmpty();
    }

    @Test
    void 여러_곳에서_동시에_맡아도_대표는_하나고_나머지는_모두_대기_줄에_오른다() throws Exception {
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<AnalysisClaimService.Result>> results = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                long jobId = 2000L + i;
                results.add(pool.submit(() -> {
                    go.await();
                    return claimService.claim(videoKey, jobId);
                }));
            }
            go.countDown();
            int leaders = 0;
            int parked = 0;
            for (Future<AnalysisClaimService.Result> result : results) {
                AnalysisClaimStore.Kind kind = result.get(20, TimeUnit.SECONDS).kind();
                leaders += kind == AnalysisClaimStore.Kind.LEADER ? 1 : 0;
                parked += kind == AnalysisClaimStore.Kind.PARKED ? 1 : 0;
            }
            assertThat(leaders).isEqualTo(1);
            assertThat(parked).isEqualTo(workers - 1);
            assertThat(waiterRepository.findByVideoKeyOrderByParkedAtAscJobIdAsc(videoKey)).hasSize(workers - 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 살아_있는_대표는_임대를_늘려_오래_걸려도_빼앗기지_않는다() {
        AnalysisClaimService.Result leader = claimService.claim(videoKey, 3001L);
        LocalDateTime before = claimRepository.findById(videoKey).orElseThrow().getLeaseUntil();
        // 임대가 거의 끝나 가도 늘리기가 돌면 다른 작업은 이어받지 못한다.
        jdbcTemplate.update("update video_analysis_claims set lease_until = ? where video_key = ?",
                LocalDateTime.now().plusSeconds(1), videoKey);
        claimService.heartbeat();

        assertThat(claimRepository.findById(videoKey).orElseThrow().getLeaseUntil()).isAfter(LocalDateTime.now().plusSeconds(30));
        assertThat(claimService.claim(videoKey, 3002L).kind()).isEqualTo(AnalysisClaimStore.Kind.PARKED);
        assertThat(claimService.sweep(LocalDateTime.now())).isZero();
        assertThat(claimRepository.findById(videoKey).orElseThrow().getOwnerToken()).isEqualTo(leader.token());
        assertThat(before).isNotNull();
    }

    @Test
    void 대표_서버가_죽으면_임대가_끝난_뒤_청소가_끊긴_대표를_다시_보내고_다시_맡지_못하면_기다리던_작업을_깨운다() {
        claimService.claim(videoKey, 4001L);
        claimService.claim(videoKey, 4002L);
        claimService.claim(videoKey, 4003L);
        // 아직 임대 안: 청소는 건드리지 않는다.
        assertThat(claimService.sweep(LocalDateTime.now())).isZero();

        // 오래 기다린 줄이어도, 대표를 지운 같은 차례에 "대표 없는 줄"로 깨우지 않는다(끊긴 대표가 먼저 다시 맡게).
        jdbcTemplate.update("update video_analysis_waiters set parked_at = ? where video_key = ?",
                LocalDateTime.now().minusMinutes(2), videoKey);
        expireLease();
        assertThat(claimService.sweep(LocalDateTime.now())).isEqualTo(1);

        verify(shareJobQueue).enqueue(4001L);
        verify(shareJobQueue, never()).enqueue(4002L);
        assertThat(claimRepository.findById(videoKey)).isEmpty();
        // 다른 서버가 같은 차례에 청소해도 이미 지운 대표는 다시 보내지 않는다.
        clearInvocations(shareJobQueue);
        claimService.sweep(LocalDateTime.now());
        verify(shareJobQueue, never()).enqueue(4001L);
        // 끊긴 대표가 다시 맡지 못하면(지워짐·실패) 대표 없는 대기 줄이 되어 다음 청소가 깨우고 줄을 지운다.
        // 같은 DB를 쓰는 다른 시험이 남긴 줄도 함께 나올 수 있어 이 영상의 두 작업만 본다.
        claimService.sweep(LocalDateTime.now().plusMinutes(1));
        verify(shareJobQueue).enqueue(4002L);
        verify(shareJobQueue).enqueue(4003L);
        verify(shareJobQueue, never()).enqueue(4001L);
        assertThat(waiterRepository.findByVideoKeyOrderByParkedAtAscJobIdAsc(videoKey)).isEmpty();
    }

    @Test
    void 끊긴_대표가_다시_맡으면_기다리던_작업은_대표가_끝날_때_깨어난다() {
        claimService.claim(videoKey, 4101L);
        claimService.claim(videoKey, 4102L);
        expireLease();
        claimService.sweep(LocalDateTime.now());

        AnalysisClaimService.Result again = claimService.claim(videoKey, 4101L);
        assertThat(again.kind()).isEqualTo(AnalysisClaimStore.Kind.LEADER);
        // 대표가 다시 있으니 대기 줄은 남은 줄이 아니다(대기 줄 기준 30초는 넘고 새 임대 60초 안).
        claimService.sweep(LocalDateTime.now().plusSeconds(40));
        verify(shareJobQueue, never()).enqueue(4102L);
        claimService.release(videoKey, 4101L, again.token(), null);
        verify(shareJobQueue).enqueue(4102L);
    }

    @Test
    void 임대가_끝난_대표는_다음_작업이_이어받고_죽은_대표의_작업은_대기_줄에_오른다() {
        claimService.claim(videoKey, 5001L);
        expireLease();

        AnalysisClaimService.Result next = claimService.claim(videoKey, 5002L);

        assertThat(next.kind()).isEqualTo(AnalysisClaimStore.Kind.LEADER);
        VideoAnalysisClaim claim = claimRepository.findById(videoKey).orElseThrow();
        assertThat(claim.getLeaderJobId()).isEqualTo(5002L);
        assertThat(claim.getOwnerToken()).isEqualTo(next.token());
        assertThat(waiterRepository.findById(5001L)).isPresent();
    }

    @Test
    void 오래_멈췄다_돌아온_옛_대표는_새_결과를_덮거나_새_대표를_풀지_못한다() throws Exception {
        // S2: 작업 A를 맡은 서버가 임대보다 오래 멈춘 사이 작업 B가 이어받는다.
        ProcessingJob a = newJob();
        ProcessingJob b = newJob();
        CountDownLatch resumeA = new CountDownLatch(1);
        CompletableFuture<Void> oldLeader = startBlocked(a, resumeA,
                () -> new PipelineOutput("옛 서버 결과", List.of(HAEUNDAE)));
        String oldToken = claimRepository.findById(videoKey).orElseThrow().getOwnerToken();
        expireLease();

        CountDownLatch finishB = new CountDownLatch(1);
        CompletableFuture<Void> newLeader = startBlocked(b, finishB,
                () -> new PipelineOutput("새 서버 결과", List.of(HAEUNDAE)));
        String newToken = claimRepository.findById(videoKey).orElseThrow().getOwnerToken();
        assertThat(newToken).isNotEqualTo(oldToken);

        // 옛 서버가 돌아와 분석을 마친다 — 저장·완료·풀기를 모두 못 한다.
        resumeA.countDown();
        oldLeader.get(10, TimeUnit.SECONDS);
        assertThat(reload(a).getStatus()).isEqualTo(JobStatus.PROCESSING);
        assertThat(resultRows()).isZero();
        VideoAnalysisClaim stillNew = claimRepository.findById(videoKey).orElseThrow();
        assertThat(stillNew.getOwnerToken()).isEqualTo(newToken);
        assertThat(stillNew.getLeaderJobId()).isEqualTo(b.getId());
        verify(shareJobQueue, never()).enqueue(anyLong());

        finishB.countDown();
        newLeader.get(10, TimeUnit.SECONDS);
        assertThat(reload(b).getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(resultRows()).isEqualTo(1);
        assertThat(resultRepository.findAll().stream().filter(r -> r.getVideoKey().equals(videoKey)).findFirst()
                .orElseThrow().getTitle()).isEqualTo("새 서버 결과");
        // 죽은 줄 알았던 A는 B의 대기 줄에 있었으므로 깨워지고, 다시 처리하면 B의 결과를 재사용해 끝난다.
        verify(shareJobQueue).enqueue(a.getId());
        placeExtractionService.processNow(a.getId(), QueuePath.KAFKA);
        ProcessingJob aDone = reload(a);
        assertThat(aDone.getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(aDone.getReusedFromJobId()).isEqualTo(b.getId());
        verify(pipelineRunner, times(2)).run(anyString(), anyLong(), any());
    }

    @Test
    void 이어받긴_뒤_옛_대표가_실패해도_새_대표가_분석_중인_작업을_실패로_덮지_못한다() throws Exception {
        ProcessingJob a = newJob();
        CountDownLatch resumeA = new CountDownLatch(1);
        CompletableFuture<Void> oldRun = startBlocked(a, resumeA, () -> {
            throw new PipelineException("파이프라인 시간 초과");
        });
        expireLease();
        // 같은 작업 A가 다시 보내져 다른 서버에서 새 토큰으로 다시 맡는다.
        AnalysisClaimService.Result retaken = claimService.claim(videoKey, a.getId());
        assertThat(retaken.kind()).isEqualTo(AnalysisClaimStore.Kind.LEADER);

        resumeA.countDown();
        oldRun.get(10, TimeUnit.SECONDS);

        assertThat(reload(a).getStatus()).isEqualTo(JobStatus.PROCESSING);
        assertThat(claimRepository.findById(videoKey).orElseThrow().getOwnerToken()).isEqualTo(retaken.token());
        claimService.release(videoKey, a.getId(), retaken.token(), null);
    }

    @Test
    void 맡는_순간_DB_오류가_한_번_나면_다시_맡아_정상으로_끝낸다() {
        // S3: 첫 시도만 실패.
        doThrow(new DataAccessResourceFailureException("연결 끊김")).doCallRealMethod()
                .when(claimStore).tryClaim(anyString(), anyLong(), anyString(), anyString(), any(), any());
        when(pipelineRunner.run(eq(videoUrl), anyLong(), any())).thenReturn(new PipelineOutput("제목", List.of(HAEUNDAE)));
        ProcessingJob job = newJob();

        placeExtractionService.processNow(job.getId(), QueuePath.KAFKA);

        assertThat(reload(job).getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(claimRepository.findById(videoKey)).isEmpty();
        assertThat(resultRows()).isEqualTo(1);
    }

    @Test
    void 맡기가_계속_DB_오류면_서버_안_합류로_분석해_작업이_사라지거나_분석_중으로_남지_않는다() {
        // S3: DB 맡기가 모두 실패해도 작업은 끝까지 처리된다(그동안 서버 사이 중복은 막지 못한다 — ADR 0083 7항).
        doThrow(new DataAccessResourceFailureException("연결 끊김"))
                .when(claimStore).tryClaim(anyString(), anyLong(), anyString(), anyString(), any(), any());
        when(pipelineRunner.run(eq(videoUrl), anyLong(), any())).thenReturn(new PipelineOutput("제목", List.of(HAEUNDAE)));
        ProcessingJob job = newJob();

        placeExtractionService.processNow(job.getId(), QueuePath.KAFKA);

        ProcessingJob done = reload(job);
        assertThat(done.getStatus()).isEqualTo(JobStatus.DONE);
        assertThat(done.getAnalysisStatus()).isEqualTo(JobStatus.DONE);
        verify(claimStore, times(3)).tryClaim(anyString(), anyLong(), anyString(), anyString(), any(), any());
        assertThat(claimRepository.findById(videoKey)).isEmpty();
        doCallRealMethod().when(claimStore).tryClaim(anyString(), anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void 대표가_다시_해도_같은_이유로_실패하면_DB_대기_줄의_작업도_같은_문구로_끝나고_줄이_지워진다() throws Exception {
        ProcessingJob first = newJob();
        ProcessingJob waiting = newJob();
        CountDownLatch fail = new CountDownLatch(1);
        CompletableFuture<Void> leader = startBlocked(first, fail, () -> {
            throw new PipelineException(PipelineRunner.SOURCE_UNAVAILABLE_MARKER + ": private");
        });
        placeExtractionService.processNow(waiting.getId(), QueuePath.KAFKA);
        assertThat(waiterRepository.findById(waiting.getId())).isPresent();

        fail.countDown();
        leader.get(10, TimeUnit.SECONDS);

        assertThat(reload(waiting).getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(reload(waiting).getErrorMessage()).isEqualTo(ProcessingJob.SOURCE_UNAVAILABLE_MESSAGE);
        assertThat(waiterRepository.findById(waiting.getId())).isEmpty();
        verify(shareJobQueue, never()).enqueue(anyLong());
    }
}

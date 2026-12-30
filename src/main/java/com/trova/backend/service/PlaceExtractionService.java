package com.trova.backend.service;

import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.ProcessingStage;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.geocoding.KakaoGeocodingService;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.pipeline.AnalysisQualityMetrics;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.limits.GeminiDailyBudget;
import com.trova.backend.pipeline.PipelineException;
import com.trova.backend.pipeline.PipelineOutput;
import com.trova.backend.pipeline.PipelineRunner;
import com.trova.backend.pipeline.PipelineStageMetrics;
import com.trova.backend.pipeline.PlaceSelection;
import com.trova.backend.pipeline.PlaceSelectionRunner;
import com.trova.backend.pipeline.PlaceVerification;
import com.trova.backend.pipeline.PlaceVerificationRunner;
import com.trova.backend.queue.QueuePath;
import com.trova.backend.replan.GeoUtils;
import com.trova.backend.queue.QueueWaitMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

@Service
public class PlaceExtractionService {

    private static final Logger log = LoggerFactory.getLogger(PlaceExtractionService.class);

    // 이 값 미만이면 Gemini가 이름 자체를 확신하지 못했다고 보고 검증 대상에 포함한다.
    private static final double LOW_CONFIDENCE_THRESHOLD = 0.5;

    // 운영은 단일 JVM(ADR 0024). 늦은 Kafka 수신은 선행 async가 끝날 때까지 기다려야
    // 처리 중인 메시지의 오프셋을 먼저 확정하지 않는다. 고정 버킷으로 잠금 보관량을 제한한다.
    private final Object[] processingLocks = createProcessingLocks();

    private static Object[] createProcessingLocks() {
        Object[] locks = new Object[256];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private final ProcessingJobLifecycleService lifecycleService;
    private final PipelineRunner pipelineRunner;
    private final KakaoGeocodingService kakaoGeocodingService;
    private final PlaceSelectionRunner placeSelectionRunner;
    private final PlaceVerificationRunner placeVerificationRunner;
    private final FoundPlaceNameStore foundPlaceNameStore;
    private final AutoDraftService autoDraftService;
    private final Executor geocodingTaskExecutor;
    private final PipelineStageMetrics stageMetrics;
    private final QueueWaitMetrics queueWaitMetrics;
    private final AnalysisReuseService analysisReuse;
    // 분석 품질 지표(T89). null이면 남기지 않는다(단위 테스트).
    private final AnalysisQualityMetrics qualityMetrics;
    // 서버 전체 Gemini 하루 몫(ADR 0079). 분석은 전체 상한까지 쓴다. null이면 확인하지 않는다(단위 테스트).
    private final GeminiDailyBudget geminiBudget;

    /** 재사용 없이(작업마다 분석) — 재사용과 상관없는 단위 테스트용. */
    PlaceExtractionService(
            ProcessingJobLifecycleService lifecycleService,
            PipelineRunner pipelineRunner,
            KakaoGeocodingService kakaoGeocodingService,
            PlaceSelectionRunner placeSelectionRunner,
            PlaceVerificationRunner placeVerificationRunner,
            FoundPlaceNameStore foundPlaceNameStore,
            AutoDraftService autoDraftService,
            Executor geocodingTaskExecutor,
            PipelineStageMetrics stageMetrics,
            QueueWaitMetrics queueWaitMetrics
    ) {
        this(lifecycleService, pipelineRunner, kakaoGeocodingService, placeSelectionRunner, placeVerificationRunner,
                foundPlaceNameStore, autoDraftService, geocodingTaskExecutor, stageMetrics, queueWaitMetrics, null, null,
                null);
    }

    /** 재사용 없이, 품질 지표(T89)를 보는 단위 테스트용. */
    PlaceExtractionService(
            ProcessingJobLifecycleService lifecycleService,
            PipelineRunner pipelineRunner,
            KakaoGeocodingService kakaoGeocodingService,
            PlaceSelectionRunner placeSelectionRunner,
            PlaceVerificationRunner placeVerificationRunner,
            FoundPlaceNameStore foundPlaceNameStore,
            AutoDraftService autoDraftService,
            Executor geocodingTaskExecutor,
            PipelineStageMetrics stageMetrics,
            QueueWaitMetrics queueWaitMetrics,
            AnalysisQualityMetrics qualityMetrics
    ) {
        this(lifecycleService, pipelineRunner, kakaoGeocodingService, placeSelectionRunner, placeVerificationRunner,
                foundPlaceNameStore, autoDraftService, geocodingTaskExecutor, stageMetrics, queueWaitMetrics, null,
                qualityMetrics, null);
    }

    @Autowired
    public PlaceExtractionService(
            ProcessingJobLifecycleService lifecycleService,
            PipelineRunner pipelineRunner,
            KakaoGeocodingService kakaoGeocodingService,
            PlaceSelectionRunner placeSelectionRunner,
            PlaceVerificationRunner placeVerificationRunner,
            FoundPlaceNameStore foundPlaceNameStore,
            AutoDraftService autoDraftService,
            @Qualifier("geocodingTaskExecutor") Executor geocodingTaskExecutor,
            PipelineStageMetrics stageMetrics,
            QueueWaitMetrics queueWaitMetrics,
            AnalysisReuseService analysisReuse,
            AnalysisQualityMetrics qualityMetrics,
            GeminiDailyBudget geminiBudget
    ) {
        this.geminiBudget = geminiBudget;
        this.qualityMetrics = qualityMetrics;
        this.analysisReuse = analysisReuse;
        this.lifecycleService = lifecycleService;
        this.pipelineRunner = pipelineRunner;
        this.kakaoGeocodingService = kakaoGeocodingService;
        this.placeSelectionRunner = placeSelectionRunner;
        this.placeVerificationRunner = placeVerificationRunner;
        this.foundPlaceNameStore = foundPlaceNameStore;
        this.autoDraftService = autoDraftService;
        this.geocodingTaskExecutor = geocodingTaskExecutor;
        this.stageMetrics = stageMetrics;
        this.queueWaitMetrics = queueWaitMetrics;
    }

    @Async("pipelineTaskExecutor")
    public void process(Long jobId) {
        processNow(jobId, QueuePath.ASYNC);
    }

    /**
     * 부른 스레드에서 끝까지 처리한다. Kafka 리스너(#244)는 처리가 끝난 뒤 메시지를 완료로 표시해야 서버가 중간에 죽었을 때
     * 같은 작업을 다시 받으므로, @Async를 거치지 않고 이걸 부른다.
     */
    public void processNow(Long jobId, QueuePath path) {
        synchronized (processingLocks[Math.floorMod(jobId.hashCode(), processingLocks.length)]) {
            processSerially(jobId, path);
        }
    }

    private void processSerially(Long jobId, QueuePath path) {
        // 시작 상태 조회/커밋 실패는 이 경로가 분석을 소유했다는 뜻이 아니다.
        // 완료된 작업일 수도 있으므로 분석 실패로 덮지 않고 호출자에게 전달한다.
        ProcessingJobLifecycleService.AnalysisStart start = lifecycleService.startAnalysisWithMetadata(jobId);
        if (start == null) {
            log.info("ProcessingJob {} 중복 분석 건너뜀(완료·실패·삭제)", jobId);
            return;
        }
        // 다른 사용자가 같은 영상을 공유했으면 분석은 한 번만(#601, ADR 0067).
        // 서버가 여러 대여도 대표는 DB에서 하나다(#718, ADR 0083).
        String videoKey = VideoKey.of(start.sourceUrl());
        AnalysisReuseService.Ticket ticket = analysisReuse == null
                ? new AnalysisReuseService.Ticket(AnalysisReuseService.Claim.DISABLED, videoKey, jobId, null, false)
                : analysisReuse.acquire(videoKey, jobId);
        if (ticket.claim() == AnalysisReuseService.Claim.PARKED) {
            // 진행 목록에는 "분석 중"으로 보이고, 갱신 시각이 새로워져 멈춘 작업으로 오인되지 않는다.
            // 같은 영상 분석이 끝나면 대표가(죽었으면 청소가) 이 작업을 대기열에 다시 넣는다.
            lifecycleService.updateStage(jobId, ProcessingStage.EXTRACTING);
            return;
        }
        if (ticket.claim() == AnalysisReuseService.Claim.BUSY) {
            // 같은 작업을 이미 다른 곳(다른 서버·직전 프로세스)이 맡고 있다. 끝내거나, 죽었으면 임대가 끝난 뒤 청소가 다시 보낸다.
            return;
        }
        // 합류해 기다렸던 작업은 그 시간이 대기열 대기가 아니므로 대기 지표(#249)에 넣지 않는다.
        boolean joinedBefore = ticket.isLeader() && ticket.joinedBefore();
        String terminalFailure = null;
        try {
            if (ticket.isLeader() && completeFromReusable(jobId, videoKey, start, ticket)) {
                return;
            }
            terminalFailure = analyze(jobId, path, start, ticket, joinedBefore);
        } finally {
            // 결정적 실패면 기다리던 작업도 같은 문구로 끝내고, 그 밖에는 다시 대기열에 넣는다.
            if (analysisReuse != null) {
                analysisReuse.release(ticket, terminalFailure);
            }
        }
    }

    /**
     * 같은 영상의 성공한 분석 결과가 있으면 AI를 부르지 않고 그 결과로 이 작업을 끝낸다. 재사용하는 것은 영상에서 뽑은 공개
     * 정보(장소·지오코딩·제목)뿐이고, 장소는 이 작업 사용자의 것으로 새로 만든다. 끝냈으면(또는 더 할 일이 없으면) true.
     */
    private boolean completeFromReusable(Long jobId, String videoKey, ProcessingJobLifecycleService.AnalysisStart start,
                                         AnalysisReuseService.Ticket ticket) {
        Optional<AnalysisReuseService.ReusableAnalysis> found =
                analysisReuse.findReusable(videoKey, start.createdAt(), !start.freshAnalysisRequested());
        if (found.isEmpty()) {
            return false;
        }
        AnalysisReuseService.ReusableAnalysis reusable = found.get();
        try {
            if (reusable.title() != null) {
                lifecycleService.setTitle(jobId, reusable.title());
            }
            if (!analysisReuse.guarded(ticket, () -> lifecycleService.completeReusedAnalysis(jobId, reusable.extracted(),
                    reusable.geocoded(), reusable.nearbyBranches(), reusable.sourceJobId()))) {
                log.info("ProcessingJob {} 재사용 결과 저장 건너뜀(더 이상 분석 진행 상태가 아님)", jobId);
                return true;
            }
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 같은 영상 결과 재사용 실패 — 새로 분석한다", jobId, e);
            return false;
        }
        analysisReuse.recordReused();
        log.info("ProcessingJob {} 같은 영상 분석 결과 재사용(원본 작업 {}): {}개 장소, AI 호출 없음",
                jobId, reusable.sourceJobId(), reusable.extracted().size());
        try {
            autoDraftService.startFor(jobId);
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 자동 초안 시작 실패", jobId, e);
        }
        return true;
    }

    /**
     * 이 영상의 분석을 맡은 작업(대표)이면 성공한 결과를 다른 사용자가 재사용할 수 있게 남긴다. DB 대표면 결과 저장·완료·실패 기록은
     * 토큰이 맞을 때만 한다 — 다른 서버가 이어받았으면 이 분석의 기록을 버린다(ADR 0083).
     * 다시 해도 같은 결정적 실패(비공개·삭제, 장소 아님, 미디어 없음)로 끝났으면 그 실패 문구를, 그 밖에는 null을 돌려준다.
     */
    private String analyze(Long jobId, QueuePath path, ProcessingJobLifecycleService.AnalysisStart start,
                           AnalysisReuseService.Ticket ticket, boolean joinedBefore) {
        String reuseKey = ticket.isLeader() ? ticket.videoKey() : null;
        String sourceUrl = start.sourceUrl();
        PipelineStageMetrics.AnalysisTiming timing = stageMetrics.startAnalysis(jobId);
        // 품질 지표(T89)에만 쓰는 값 — 실패해도 그때까지 안 것을 남긴다.
        Integer candidateCount = null;
        int nameMismatches = 0;
        try {
            if (joinedBefore) {
                log.info("ProcessingJob {} 파이프라인 시작({}, 같은 영상 분석 합류 뒤 직접 분석): {}", jobId, path.tag(), sourceUrl);
            } else {
                // 작업이 만들어진 뒤 여기까지 기다린 시간(#249) — 대기열 경로별로 비교한다.
                long waitMs = queueWaitMetrics.recordKnownCreatedAt(start.createdAt(), path);
                log.info("ProcessingJob {} 파이프라인 시작({}, 대기 {}ms): {}", jobId, path.tag(), waitMs, sourceUrl);
            }

            if (geminiBudget != null && !geminiBudget.analysisHasRoom()) {
                // 오늘 몫을 다 썼으면 영상을 받기 전에 멈춘다. 구글 하루 한도 소진(#63)과 같은 문구로 끝나게 표식을 붙인다.
                throw new PipelineException(PipelineRunner.DAILY_QUOTA_MARKER + " 서버 하루 상한 도달");
            }
            timing.stage(ProcessingStage.EXTRACTING);
            lifecycleService.updateStage(jobId, ProcessingStage.EXTRACTING);
            // 분석이 끝나기 전에 제목·찾은 장소 이름을 앱에 보여줄 수 있게 바로 반영한다(#51).
            PipelineOutput output = pipelineRunner.run(sourceUrl, jobId, progress -> {
                if (progress.title() != null) {
                    lifecycleService.setTitle(jobId, progress.title());
                }
                if (progress.placeNames() != null) {
                    foundPlaceNameStore.put(jobId, progress.placeNames());
                }
            });
            log.info("ProcessingJob {} 파이프라인 완료: {}개 장소 추출", jobId, output.places().size());
            candidateCount = output.candidateCount();
            // 추출 시간 중 어디가 느린지(#194) — 받기·오디오·화면·Gemini를 로그 한 줄과 지표로.
            String stageLine = stageMetrics.record(jobId, output.timings());
            if (stageLine != null) {
                log.info("ProcessingJob {} 단계 시간: {}", jobId, stageLine);
            }
            String resourceLine = stageMetrics.recordResources(jobId, output.resources());
            if (resourceLine != null) {
                log.info("ProcessingJob {} Python 자원: {}", jobId, resourceLine);
            }

            // 결과에 제목이 없으면 진행 중에 받은 제목을 지우지 않는다(#414).
            if (output.title() != null) {
                lifecycleService.setTitle(jobId, output.title());
            }

            // 장소가 0곳이면 완료로 끝내지 않는다 — 결과 화면에 보여줄 게 없고, 영상 기록(저장된 장소 기준)에도
            // 남지 않아 사용자가 무슨 일이 있었는지 알 수 없었다(#55). 실패로 남겨 처리 중 목록에서 이유를 보여준다.
            if (output.places().isEmpty()) {
                log.info("ProcessingJob {} 장소 0곳 — 장소 없음으로 실패 처리", jobId);
                markFailed(ticket, jobId, ProcessingJob.NO_PLACES_MESSAGE);
                timing.finish(PipelineStageMetrics.Outcome.NO_PLACES);
                recordQuality(jobId, sourceUrl, AnalysisQualityMetrics.zeroOutcome(candidateCount), 0, candidateCount, 0);
                return null;
            }

            List<ExtractedPlace> extractedList = output.places();
            List<GeocodingResult> geocodedList = new ArrayList<>();

            timing.stage(ProcessingStage.GEOCODING);
            lifecycleService.updateStage(jobId, ProcessingStage.GEOCODING);
            long geocodingStart = System.currentTimeMillis();
            // 주소·이름 후보 검색은 장소마다 독립적인 카카오 호출이라 동시에 보낸다(#7).
            List<CompletableFuture<GeocodingResult>> candidateSearches = extractedList.stream()
                    .map(extracted -> CompletableFuture.supplyAsync(
                            () -> kakaoGeocodingService.searchCandidates(
                                    extracted.nameCandidates(), extracted.region(), extracted.address(), jobId),
                            geocodingTaskExecutor))
                    .toList();
            // 지역 중심 폴백만은 같은 영상 안에서 이미 확정된 다른 장소와 좌표가 겹치는 걸 막아야 해서,
            // 지금까지 확정된 좌표를 누적하며 장소 순서대로 하나씩 처리한다.
            Set<String> usedCoordinateKeys = new HashSet<>();
            for (int i = 0; i < extractedList.size(); i++) {
                ExtractedPlace extracted = extractedList.get(i);
                GeocodingResult geocoded = candidateSearches.get(i).join();
                if (geocoded.latitude() == null) {
                    geocoded = kakaoGeocodingService.resolveRegionFallback(
                            extracted.nameCandidates(), extracted.region(), usedCoordinateKeys, jobId);
                }
                if (geocoded.latitude() != null) {
                    usedCoordinateKeys.add(geocoded.coordinateKey());
                }
                geocodedList.add(geocoded);
            }
            log.info("ProcessingJob {} 지오코딩 {}곳: {}ms", jobId, extractedList.size(), System.currentTimeMillis() - geocodingStart);
            // 재검토·검증 전, 카카오 1등이 모델이 낸 이름과 맞지 않은 곳(품질 지표 T89). 계산 실패는 0으로 둔다.
            nameMismatches = AnalysisQualityMetrics.countNameMismatches(extractedList, geocodedList);

            timing.stage(ProcessingStage.SELECTING);
            lifecycleService.updateStage(jobId, ProcessingStage.SELECTING);
            geocodedList = selectAmongAlternatives(jobId, extractedList, geocodedList);
            Map<Integer, String> nearbyBranches = findNearbyBranches(jobId, geocodedList);

            timing.stage(ProcessingStage.VERIFYING);
            lifecycleService.updateStage(jobId, ProcessingStage.VERIFYING);
            geocodedList = verifyUncertainMatches(jobId, extractedList, geocodedList);

            timing.stage(ProcessingStage.SAVING);
            lifecycleService.updateStage(jobId, ProcessingStage.SAVING);
            List<GeocodingResult> verified = geocodedList;
            nearbyBranches.keySet().removeIf(i -> verified.get(i).latitude() == null); // 검증으로 좌표를 버린 곳은 표시하지 않는다
            if (reuseKey != null) {
                // 사용자 장소로 저장하기 전의 파이프라인 출력만 남긴다 — 사용자가 나중에 고친 내용은 들어가지 않는다.
                analysisReuse.save(ticket, reuseKey, jobId, output.title(), extractedList, geocodedList, nearbyBranches);
            }
            List<GeocodingResult> toSave = geocodedList;
            if (!guarded(ticket, () -> lifecycleService.completeAnalysis(jobId, extractedList, toSave, nearbyBranches))) {
                log.info("ProcessingJob {} 결과 저장 건너뜀(더 이상 분석 진행 상태가 아님)", jobId);
                timing.finish(PipelineStageMetrics.Outcome.DISCARDED);
                return null;
            }
            timing.finish(PipelineStageMetrics.Outcome.SUCCESS);
            recordQuality(jobId, sourceUrl, AnalysisQualityMetrics.Outcome.PLACES, extractedList.size(), candidateCount,
                    nameMismatches);
            log.info("ProcessingJob {} DONE", jobId);

            // 공유만 해 두면 일정까지 짜 두게(#136). 실패해도 분석 결과는 이미 완료다.
            try {
                autoDraftService.startFor(jobId);
            } catch (RuntimeException e) {
                log.warn("ProcessingJob {} 자동 초안 시작 실패", jobId, e);
            }
            return null;
        } catch (Exception e) {
            // 실패 상태를 DB에 기록하는 복구 시간은 실패한 단계의 실행 시간과 분리한다.
            timing.finish(PipelineStageMetrics.Outcome.FAILURE);
            recordQuality(jobId, sourceUrl, AnalysisQualityMetrics.failureOutcome(e), null, candidateCount, nameMismatches);
            log.error("ProcessingJob {} 처리 실패", jobId, e);
            // 하루 한도 소진은 앱이 원인과 다시 가능한 시점을 알려줄 수 있게 정해진 문구로 남긴다(#63).
            String message = e.getMessage() == null ? "" : e.getMessage();
            // 다시 해도 같은 실패면 합류해 기다리던 작업도 같은 문구로 끝낸다(#601). 하루 한도·속도 제한·시간 초과는 일시적이라 넣지 않는다.
            String terminal = null;
            if (message.contains(PipelineRunner.DAILY_QUOTA_MARKER)) {
                if (geminiBudget != null) {
                    // 구글이 소진을 알려 왔으면 남은 몫을 0으로 만들어 부가 기능과 다음 분석도 헛되이 부르지 않게 한다.
                    geminiBudget.markExhausted();
                }
                markFailed(ticket, jobId, ProcessingJob.AI_QUOTA_MESSAGE);
            } else if (message.contains(PipelineRunner.SOURCE_RATE_LIMIT_MARKER)) {
                // 인스타 속도 제한도 원인을 알려야 사용자가 무작정 다시 누르지 않는다(#65).
                markFailed(ticket, jobId, ProcessingJob.SOURCE_RATE_LIMIT_MESSAGE);
            } else if (message.contains(PipelineRunner.NOT_PLACE_CONTENT_MARKER)) {
                // 장소를 소개하지 않는 콘텐츠(#206) — 2차 분석 없이 멈췄다.
                terminal = ProcessingJob.NOT_PLACE_CONTENT_MESSAGE;
                markFailed(ticket, jobId, ProcessingJob.NOT_PLACE_CONTENT_MESSAGE);
            } else if (message.contains(PipelineRunner.NO_MEDIA_MARKER)) {
                // 사진 게시물에서 사진도 설명도 못 받음(#196) — 다시 해도 같다.
                terminal = ProcessingJob.NO_MEDIA_MESSAGE;
                markFailed(ticket, jobId, ProcessingJob.NO_MEDIA_MESSAGE);
            } else if (message.contains(PipelineRunner.SOURCE_UNAVAILABLE_MARKER)) {
                // 비공개·삭제·로그인 필요(#257) — 다시 해도 같다.
                terminal = ProcessingJob.SOURCE_UNAVAILABLE_MESSAGE;
                markFailed(ticket, jobId, ProcessingJob.SOURCE_UNAVAILABLE_MESSAGE);
            } else {
                markFailed(ticket, jobId, e.getMessage());
            }
            return terminal;
        } finally {
            timing.close();
            foundPlaceNameStore.clear(jobId);
        }
    }

    private boolean guarded(AnalysisReuseService.Ticket ticket, BooleanSupplier work) {
        return analysisReuse == null ? work.getAsBoolean() : analysisReuse.guarded(ticket, work);
    }

    /** 실패 기록도 울타리 안에서 — 다른 서버가 이어받아 분석 중인 작업을 옛 서버가 실패로 덮지 않게(ADR 0083). */
    private void markFailed(AnalysisReuseService.Ticket ticket, Long jobId, String message) {
        guarded(ticket, () -> {
            lifecycleService.markAnalysisFailed(jobId, message);
            return true;
        });
    }

    /** 분석 한 건의 품질 지표(T89). 결과 저장을 건너뛴 작업(DISCARDED)과 재사용 작업은 분석 결과가 아니라 남기지 않는다. */
    private void recordQuality(Long jobId, String sourceUrl, AnalysisQualityMetrics.Outcome outcome, Integer places,
                               Integer candidates, int nameMismatches) {
        if (qualityMetrics == null) {
            return;
        }
        try {
            qualityMetrics.record(jobId, AnalysisQualityMetrics.platform(sourceUrl), outcome, places, candidates, nameMismatches);
        } catch (RuntimeException e) {
            log.warn("ProcessingJob {} 분석 품질 지표 기록 실패", jobId, e);
        }
    }

    /**
     * 카카오 검색이 후보를 여러 개 반환한 장소만 모아서 Gemini로 한 번에 "문맥상 제일
     * 맞는 후보"를 고르게 한다. candidateIndex 0(카카오 1등, 원래 채택값)을 그대로
     * 유지하면 아무 변경도 하지 않고, 다른 후보를 고르면 그 후보의 좌표/이름/주소로
     * 교체하며, 어느 후보도 안 맞다고 판단하면(null) 좌표를 비운다(틀린 좌표보다
     * 없는 게 낫다는 원칙과 동일). 재검토 대상이 없으면 호출 자체를 생략한다.
     */
    // 영상 속 다른 장소들의 중심에서 이보다 멀면 체인점 지점을 잘못 골랐을 수 있다고 본다(#414).
    static final double OUTLIER_KM = 3.0;
    static final int BRANCH_SEARCH_RADIUS_METERS = 3000;

    /**
     * 다른 지점일 수 있는 체인점 찾기(#414). 카카오 검색은 위치 조건 없이 1등을 고르므로, 홍대 영상의 이삭토스트가 5.7km 떨어진
     * 명동성당점으로 잡혔다. 좌표가 있는 장소가 3곳 이상일 때 중심(위도·경도 중앙값)에서 3km 넘게 떨어진 장소는
     * 중심 3km 안에 같은 상호가 있는지 찾아 그 지점 이름을 돌려준다(결과 순번 → 지점 이름).
     * 자동으로 바꾸지는 않는다 — 지점 자체가 목적지이거나 여러 도시를 도는 영상에서 틀리게 바뀌어(리뷰 C3),
     * 앱이 "다른 지점일 수 있어요"로 보여 주고 사용자가 고른다.
     */
    Map<Integer, String> findNearbyBranches(Long jobId, List<GeocodingResult> geocodedList) {
        Map<Integer, String> branches = new HashMap<>();
        List<GeocodingResult> located = geocodedList.stream().filter(g -> g.latitude() != null).toList();
        if (located.size() < 3) {
            return branches;
        }
        double centerLat = median(located.stream().map(GeocodingResult::latitude).toList());
        double centerLng = median(located.stream().map(GeocodingResult::longitude).toList());
        for (int i = 0; i < geocodedList.size(); i++) {
            GeocodingResult g = geocodedList.get(i);
            if (g.latitude() == null || g.matchedName() == null
                    || GeoUtils.haversineKm(centerLat, centerLng, g.latitude(), g.longitude()) <= OUTLIER_KM) {
                continue;
            }
            int index = i;
            kakaoGeocodingService.findBranchNear(g.matchedName(), centerLat, centerLng, BRANCH_SEARCH_RADIUS_METERS, jobId)
                    .filter(branch -> !branch.matchedName().equals(g.matchedName()))
                    .ifPresent(branch -> {
                        log.info("ProcessingJob {} 다른 지점일 수 있음: {} (근처 {})", jobId, g.matchedName(), branch.matchedName());
                        branches.put(index, branch.matchedName());
                    });
        }
        return branches;
    }

    private static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) / 2;
    }

    private List<GeocodingResult> selectAmongAlternatives(
            Long jobId, List<ExtractedPlace> extractedList, List<GeocodingResult> geocodedList
    ) {
        List<PlaceSelectionRunner.SelectionCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < extractedList.size(); i++) {
            ExtractedPlace extracted = extractedList.get(i);
            GeocodingResult geocoded = geocodedList.get(i);
            if (geocoded.latitude() == null || geocoded.alternativeCandidates().isEmpty()) {
                continue;
            }

            List<PlaceSelectionRunner.CandidateOption> options = new ArrayList<>();
            options.add(new PlaceSelectionRunner.CandidateOption(
                    0, geocoded.matchedName(), geocoded.address(), geocoded.roadAddress(), geocoded.kakaoCategoryName()));
            int candidateIndex = 1;
            for (KakaoKeywordSearchResponse.Document alt : geocoded.alternativeCandidates()) {
                options.add(new PlaceSelectionRunner.CandidateOption(
                        candidateIndex++, alt.placeName(), alt.addressName(), alt.roadAddressName(), alt.categoryName()));
            }

            candidates.add(new PlaceSelectionRunner.SelectionCandidate(i, extracted.name(), extracted.region(), options));
        }

        if (candidates.isEmpty()) {
            return geocodedList;
        }

        log.info("ProcessingJob {} 장소 {}개 후보 재검토 시작", jobId, candidates.size());
        List<PlaceSelection> selections;
        try {
            selections = placeSelectionRunner.run(candidates, jobId);
        } catch (RuntimeException e) {
            // 재검토는 정확도를 올리는 선택 단계다 — 시간 초과·실패로 이미 찾은 장소까지 버리지 않는다(#625, 앱 실측 50번).
            skipOptionalStage(jobId, "후보 재검토", "카카오 결과를 그대로 씁니다", e);
            return geocodedList;
        }

        List<GeocodingResult> result = new ArrayList<>(geocodedList);
        for (PlaceSelection selection : selections) {
            int index = selection.index();
            Integer selectedCandidateIndex = selection.selectedCandidateIndex();
            if (selectedCandidateIndex == null) {
                log.info("ProcessingJob {} 어느 후보도 맞지 않아 좌표 폐기: {}",
                        jobId, extractedList.get(index).name());
                result.set(index, GeocodingResult.empty());
            } else if (selectedCandidateIndex != 0) {
                GeocodingResult original = geocodedList.get(index);
                KakaoKeywordSearchResponse.Document chosen =
                        original.alternativeCandidates().get(selectedCandidateIndex - 1);
                log.info("ProcessingJob {} 카카오 1등 대신 다른 후보 채택: {} -> {}",
                        jobId, original.matchedName(), chosen.placeName());
                result.set(index, GeocodingResult.fromDocument(chosen));
            }
        }
        return result;
    }

    /** 재검토·검증 실패는 경고만 남기고 건너뛴다. 서버 종료 같은 인터럽트는 건너뛰지 않고 그대로 실패시킨다. */
    private static void skipOptionalStage(Long jobId, String stage, String fallback, RuntimeException e) {
        if (Thread.currentThread().isInterrupted()) {
            throw e;
        }
        log.warn("ProcessingJob {} {} 실패 — 건너뛰고 {}: {}", jobId, stage, fallback, e.getMessage(), e);
    }

    /**
     * 좌표는 있지만 확신하기 어려운 매칭(region-only 폴백이거나 원래 이름 확신도가 낮음)만
     * 모아서 Gemini로 한 번에 검증하고, 검증에 실패한 것만 좌표를 비운다. 검증 대상이 없으면
     * 호출 자체를 생략한다(비용 절약).
     */
    private List<GeocodingResult> verifyUncertainMatches(
            Long jobId, List<ExtractedPlace> extractedList, List<GeocodingResult> geocodedList
    ) {
        List<PlaceVerificationRunner.VerificationCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < extractedList.size(); i++) {
            ExtractedPlace extracted = extractedList.get(i);
            GeocodingResult geocoded = geocodedList.get(i);
            if (geocoded.latitude() == null) {
                continue;
            }
            boolean isFallback = geocoded.matchedName() == null;
            boolean isLowConfidence =
                    extracted.confidence() == null || extracted.confidence() < LOW_CONFIDENCE_THRESHOLD;
            if (isFallback || isLowConfidence) {
                candidates.add(new PlaceVerificationRunner.VerificationCandidate(
                        i, extracted.name(), extracted.region()));
            }
        }

        if (candidates.isEmpty()) {
            return geocodedList;
        }

        log.info("ProcessingJob {} 장소 {}개 검증 시작", jobId, candidates.size());
        List<PlaceVerification> verdicts;
        try {
            verdicts = placeVerificationRunner.run(candidates, jobId);
        } catch (RuntimeException e) {
            // 검증 대상은 좌표를 믿을 근거가 없는 것들이다(지역 중심 폴백·확신도 낮음). 검증을 못 했으면 틀린 좌표보다
            // 없는 게 낫다 — 좌표만 비우고 장소는 남긴다. 다른 장소와 작업은 그대로 완료한다(#625, PR #626 검토).
            skipOptionalStage(jobId, "장소 검증", "검증 대상 " + candidates.size() + "개의 좌표만 비웁니다", e);
            List<GeocodingResult> cleared = new ArrayList<>(geocodedList);
            for (PlaceVerificationRunner.VerificationCandidate candidate : candidates) {
                cleared.set(candidate.index(), GeocodingResult.empty());
            }
            return cleared;
        }
        Map<Integer, Boolean> validByIndex = verdicts.stream()
                .collect(Collectors.toMap(PlaceVerification::index, PlaceVerification::valid));

        List<GeocodingResult> result = new ArrayList<>(geocodedList);
        for (Map.Entry<Integer, Boolean> entry : validByIndex.entrySet()) {
            if (!entry.getValue()) {
                log.info("ProcessingJob {} 장소 검증 실패로 좌표 폐기: {}",
                        jobId, extractedList.get(entry.getKey()).name());
                result.set(entry.getKey(), GeocodingResult.empty());
            }
        }
        return result;
    }
}

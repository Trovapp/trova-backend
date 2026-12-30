package com.trova.backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.entity.VideoAnalysisResult;
import com.trova.backend.geocoding.GeocodingResult;
import com.trova.backend.pipeline.ExtractedPlace;
import com.trova.backend.queue.ShareJobQueue;
import com.trova.backend.repository.VideoAnalysisResultRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * 다른 사용자가 같은 영상을 공유했을 때 AI 분석을 한 번만 돌린다(#601, ADR 0067).
 *
 * <ul>
 *   <li>진행 중 합류: 같은 영상(VideoKey) 분석을 맡은 작업(대표)이 있으면, 새 작업은 분석 슬롯을 잡지 않고 대기 목록에만
 *       이름을 올린 채 돌아간다(작업은 PROCESSING 그대로). 대표가 끝나면(성공·실패 모두) 대기 작업을 대기열에 다시 넣는다 —
 *       성공했으면 다시 처리할 때 저장된 결과를 재사용하고, 실패했으면 그중 하나가 새 대표가 되어 직접 분석한다.</li>
 *   <li>최근 결과 재사용: 같은 영상의 성공한 분석 결과가 재사용 기간(기본 7일) 안에 있으면 AI를 부르지 않는다.</li>
 * </ul>
 * 대표·대기 목록은 DB에 둔다({@link AnalysisClaimService}, #718, ADR 0083) — 서버가 여러 대여도 영상마다 대표는 하나고,
 * 대표 서버가 죽으면 임대가 끝난 뒤 다른 서버가 기다리던 작업을 깨운다. DB 맡기가 실패하거나 끄면
 * ({@code app.analysis-claim.enabled=false}) 예전처럼 이 서버 메모리에서만 합류한다.
 */
@Service
public class AnalysisReuseService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisReuseService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<StoredPlace>> STORED_PLACES = new TypeReference<>() { };

    public enum Claim {
        /** 이 작업이 이 영상의 분석을 맡는다. 끝나면 반드시 {@link #release}를 부른다. */
        LEADER,
        /** 같은 영상 분석이 진행 중이라 대기 목록에 올렸다. 지금은 아무것도 하지 않고 돌아간다. */
        PARKED,
        /** 재사용을 껐다 — 예전처럼 작업마다 분석한다. */
        DISABLED,
        /** 같은 작업이 이미 이 영상의 대표다(다시 받은 메시지·다시 보내기). 아무것도 하지 않고 돌아간다(ADR 0083). */
        BUSY
    }

    /**
     * 분석 한 건이 받은 몫. token은 DB 대표일 때만 있고, 있으면 결과 저장·완료·실패 기록을 토큰이 맞을 때만 한다(ADR 0083).
     * token이 없는 대표는 메모리 합류(예전 방식)다.
     */
    public record Ticket(Claim claim, String videoKey, Long jobId, String token, boolean joinedBefore) {
        public boolean isLeader() {
            return claim == Claim.LEADER;
        }
    }

    /** 다시 쓸 분석 결과 — 영상에서 뽑은 공개 정보만 있다. */
    public record ReusableAnalysis(
            Long sourceJobId, String title, List<ExtractedPlace> extracted, List<GeocodingResult> geocoded,
            Map<Integer, String> nearbyBranches
    ) { }

    /**
     * JSON으로 남기는 장소 한 곳. ExtractedPlace·GeocodingResult의 필드 중 저장할 것만 고른다(카카오 대안 후보 목록은
     * 분석 중 선택에만 쓰여 저장하지 않는다). 사용자 데이터 필드는 일부러 없다.
     */
    record StoredPlace(
            String name, String region, String category, Double confidence, Integer dayNumber, Integer orderInDay,
            List<String> nameCandidates, String extractedAddress, List<String> videoNotes,
            Double latitude, Double longitude, String matchedName, String phone, String address, String roadAddress,
            String kakaoCategoryName, String kakaoPlaceUrl, String nearbyBranch
    ) { }

    private static final class Flight {
        private final Long leaderJobId;
        private final Set<Long> waiters = new LinkedHashSet<>();
        private boolean finished;

        private Flight(Long leaderJobId) {
            this.leaderJobId = leaderJobId;
        }
    }

    private final VideoAnalysisResultRepository repository;
    private final ProcessingJobLifecycleService lifecycleService;
    private final ObjectProvider<ShareJobQueue> shareJobQueue;
    private final boolean enabled;
    private final Duration window;
    private final Clock clock;
    private final Counter reusedCounter;
    private final Counter parkedCounter;
    private final ConcurrentHashMap<String, Flight> flights = new ConcurrentHashMap<>();
    // 합류해 기다린 적이 있는 작업 — 다시 처리될 때 대기열 대기 지표에서 뺀다(그 시간은 대기열 대기가 아니다).
    private final Set<Long> joinedJobs = ConcurrentHashMap.newKeySet();
    // DB 대표·대기 줄(ADR 0083). null이면(단위 테스트) 메모리 합류만 쓴다.
    private final AnalysisClaimService claimService;

    @Autowired
    public AnalysisReuseService(
            VideoAnalysisResultRepository repository,
            ProcessingJobLifecycleService lifecycleService,
            ObjectProvider<ShareJobQueue> shareJobQueue,
            MeterRegistry meterRegistry,
            AnalysisClaimService claimService,
            @Value("${app.analysis-reuse.enabled:true}") boolean enabled,
            @Value("${app.analysis-reuse.window-days:7}") int windowDays
    ) {
        this(repository, lifecycleService, shareJobQueue, meterRegistry, enabled, Duration.ofDays(windowDays),
                Clock.systemDefaultZone(), claimService);
    }

    AnalysisReuseService(
            VideoAnalysisResultRepository repository, ProcessingJobLifecycleService lifecycleService,
            ObjectProvider<ShareJobQueue> shareJobQueue, MeterRegistry meterRegistry, boolean enabled, Duration window,
            Clock clock
    ) {
        this(repository, lifecycleService, shareJobQueue, meterRegistry, enabled, window, clock, null);
    }

    AnalysisReuseService(
            VideoAnalysisResultRepository repository, ProcessingJobLifecycleService lifecycleService,
            ObjectProvider<ShareJobQueue> shareJobQueue, MeterRegistry meterRegistry, boolean enabled, Duration window,
            Clock clock, AnalysisClaimService claimService
    ) {
        this.claimService = claimService;
        this.repository = repository;
        this.lifecycleService = lifecycleService;
        this.shareJobQueue = shareJobQueue;
        this.enabled = enabled;
        this.window = window;
        this.clock = clock;
        // 관리자 지표: 분석을 새로 돌리지 않고 끝낸 작업 수 / 진행 중 분석에 합류해 기다린 횟수.
        this.reusedCounter = meterRegistry.counter("trova.analysis.reuse", "kind", "reused");
        this.parkedCounter = meterRegistry.counter("trova.analysis.reuse", "kind", "joined");
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 이 영상의 분석을 맡거나(대표), 진행 중인 분석의 대기 줄에 오른다. DB 대표가 켜져 있으면 DB에서(서버 사이에서도 하나),
     * DB가 실패하면 이 서버 메모리에서 합류한다 — 작업은 사라지지 않고 끝까지 처리된다(그동안 서버 사이 중복은 막지 못한다).
     */
    public Ticket acquire(String videoKey, Long jobId) {
        if (!enabled) {
            return new Ticket(Claim.DISABLED, videoKey, jobId, null, false);
        }
        if (claimService != null && claimService.isEnabled()) {
            try {
                AnalysisClaimService.Result result = claimService.claim(videoKey, jobId);
                switch (result.kind()) {
                    case LEADER:
                        joinedJobs.remove(jobId);
                        return new Ticket(Claim.LEADER, videoKey, jobId, result.token(), result.joinedBefore());
                    case PARKED:
                        parkedCounter.increment();
                        log.info("ProcessingJob {} 같은 영상 분석(작업 {}) 진행 중 — 끝나면 결과를 받는다", jobId, result.leaderJobId());
                        return new Ticket(Claim.PARKED, videoKey, jobId, null, false);
                    default:
                        log.info("ProcessingJob {} 같은 작업이 이미 이 영상을 분석 중 — 건너뜀", jobId);
                        return new Ticket(Claim.BUSY, videoKey, jobId, null, false);
                }
            } catch (RuntimeException e) {
                log.warn("ProcessingJob {} 같은 영상 맡기 DB 실패 — 이 서버 안에서만 합류해 분석한다", jobId, e);
            }
        }
        Claim local = claim(videoKey, jobId);
        boolean joined = local == Claim.LEADER && consumeJoined(jobId);
        return new Ticket(local, videoKey, jobId, null, joined);
    }

    /** 대표가 끝났을 때(성공·실패·예외 모두). DB 대표면 토큰이 맞을 때만 풀고 깨운다. */
    public void release(Ticket ticket, String terminalFailure) {
        if (!ticket.isLeader()) {
            return;
        }
        if (ticket.token() != null) {
            claimService.release(ticket.videoKey(), ticket.jobId(), ticket.token(), terminalFailure);
        } else {
            release(ticket.videoKey(), ticket.jobId(), terminalFailure);
        }
    }

    /**
     * 결과 저장·완료·실패 기록의 울타리(ADR 0083). DB 대표면 대표 행을 토큰으로 잠근 트랜잭션 안에서 work를 돌리고,
     * 다른 서버가 이어받았으면 work를 부르지 않고 false. 메모리 합류·재사용 꺼짐이면 그냥 돌린다.
     */
    public boolean guarded(Ticket ticket, BooleanSupplier work) {
        if (ticket == null || ticket.token() == null) {
            return work.getAsBoolean();
        }
        Optional<Boolean> result = claimService.fenced(ticket.videoKey(), ticket.token(), work);
        if (result.isEmpty()) {
            log.warn("ProcessingJob {} 같은 영상 대표를 다른 작업이 이어받음 — 이 분석의 기록을 버린다", ticket.jobId());
            return false;
        }
        return result.get();
    }

    /** 메모리 합류(예전 방식). 호출자는 작업 잠금을 잡고 있다. */
    public Claim claim(String videoKey, Long jobId) {
        if (!enabled) {
            return Claim.DISABLED;
        }
        while (true) {
            Flight mine = new Flight(jobId);
            Flight current = flights.putIfAbsent(videoKey, mine);
            if (current == null || current.leaderJobId.equals(jobId)) {
                return Claim.LEADER;
            }
            synchronized (current) {
                if (!current.finished) {
                    current.waiters.add(jobId);
                    joinedJobs.add(jobId);
                    parkedCounter.increment();
                    log.info("ProcessingJob {} 같은 영상 분석(작업 {}) 진행 중 — 끝나면 결과를 받는다", jobId, current.leaderJobId);
                    return Claim.PARKED;
                }
            }
            // 막 끝난 대표가 아직 표에서 빠지지 않았다 — 빠진 뒤 다시 시도한다.
            flights.remove(videoKey, current);
        }
    }

    /** 합류해 기다린 적이 있으면 true를 돌려주고 표시를 지운다. */
    public boolean consumeJoined(Long jobId) {
        return joinedJobs.remove(jobId);
    }

    /** 대표가 성공했거나 일시적으로 실패했을 때 — 대기 작업을 대기열에 다시 넣는다. */
    public void release(String videoKey, Long jobId) {
        release(videoKey, jobId, null);
    }

    /**
     * 대표가 끝났을 때(성공·실패·예외 모두) 부른다. 결과 저장이 커밋된 뒤에 불러야 다시 처리되는 대기 작업이 결과를 본다.
     * terminalFailure가 있으면(비공개·장소 아님·미디어 없음처럼 다시 해도 같은 실패) 대기 작업도 같은 문구로 바로 실패 처리한다 —
     * 다시 넣으면 대기 작업이 하나씩 차례로 같은 분석을 반복해 비용은 그대로고 기다림만 길어진다(PR #602 검수 중간-2).
     * 그 밖에는 대기 작업을 대기열에 다시 넣는다 — 넣지 못하면 멈춘 작업 다시 보내기가 나중에 다시 보낸다.
     */
    public void release(String videoKey, Long jobId, String terminalFailure) {
        Flight flight = flights.get(videoKey);
        if (flight == null || !flight.leaderJobId.equals(jobId)) {
            return;
        }
        List<Long> waiters;
        synchronized (flight) {
            flight.finished = true;
            waiters = new ArrayList<>(flight.waiters);
        }
        flights.remove(videoKey, flight);
        if (terminalFailure != null) {
            for (Long waiter : waiters) {
                joinedJobs.remove(waiter);
                try {
                    if (lifecycleService.failAnalysisIfInProgress(waiter, terminalFailure)) {
                        log.info("ProcessingJob {} 같은 영상 분석(작업 {})이 다시 해도 같은 이유로 실패 — 같은 문구로 끝냄: {}",
                                waiter, jobId, terminalFailure);
                    }
                } catch (RuntimeException e) {
                    log.warn("ProcessingJob {} 같은 영상 실패 반영 실패 — 멈춘 작업 다시 보내기에 맡김", waiter, e);
                }
            }
            return;
        }
        ShareJobQueue queue = shareJobQueue.getIfAvailable();
        for (Long waiter : waiters) {
            try {
                if (queue == null) {
                    throw new IllegalStateException("ShareJobQueue 없음");
                }
                queue.enqueue(waiter);
            } catch (RuntimeException e) {
                log.warn("ProcessingJob {} 같은 영상 분석 뒤 다시 넣기 실패 — 멈춘 작업 다시 보내기에 맡김", waiter, e);
            }
        }
    }

    /**
     * 재사용할 결과. allowRecent면 재사용 기간 안의 최신 성공 결과를, 아니면("다시 분석하기") 이 작업이 만들어진 뒤에
     * 끝난 결과(=기다리던 분석의 결과)만 돌려준다. 실패한 분석은 결과를 남기지 않으므로 여기에 나오지 않는다.
     */
    public Optional<ReusableAnalysis> findReusable(String videoKey, LocalDateTime jobCreatedAt, boolean allowRecent) {
        if (!enabled) {
            return Optional.empty();
        }
        LocalDateTime from;
        if (allowRecent) {
            from = LocalDateTime.now(clock).minus(window);
        } else if (jobCreatedAt != null) {
            from = jobCreatedAt;
        } else {
            return Optional.empty();
        }
        try {
            return repository.findFirstByVideoKeyAndCreatedAtGreaterThanEqualOrderByCreatedAtDescIdDesc(videoKey, from)
                    .flatMap(AnalysisReuseService::toReusable);
        } catch (RuntimeException e) {
            log.warn("같은 영상 분석 결과 조회 실패 — 새로 분석한다: {}", videoKey, e);
            return Optional.empty();
        }
    }

    /** 성공한 분석 결과를 남긴다. 실패해도 분석 자체는 계속한다(다음 공유가 새로 분석할 뿐). */
    public void save(String videoKey, Long sourceJobId, String title, List<ExtractedPlace> extracted,
                     List<GeocodingResult> geocoded, Map<Integer, String> nearbyBranches) {
        save(null, videoKey, sourceJobId, title, extracted, geocoded, nearbyBranches);
    }

    /** ticket이 DB 대표면 토큰이 맞을 때만 남긴다 — 멈췄다 돌아온 옛 서버의 결과가 새 결과보다 늦게 쌓이지 않게. */
    public void save(Ticket ticket, String videoKey, Long sourceJobId, String title, List<ExtractedPlace> extracted,
                     List<GeocodingResult> geocoded, Map<Integer, String> nearbyBranches) {
        if (!enabled || extracted.isEmpty() || extracted.size() != geocoded.size()) {
            return;
        }
        try {
            List<StoredPlace> places = new ArrayList<>();
            for (int i = 0; i < extracted.size(); i++) {
                ExtractedPlace e = extracted.get(i);
                GeocodingResult g = geocoded.get(i);
                places.add(new StoredPlace(e.name(), e.region(), e.category(), e.confidence(), e.dayNumber(),
                        e.orderInDay(), e.nameCandidates(), e.address(), e.videoNotes(),
                        g.latitude(), g.longitude(), g.matchedName(), g.phone(), g.address(), g.roadAddress(),
                        g.kakaoCategoryName(), g.kakaoPlaceUrl(), nearbyBranches.get(i)));
            }
            LocalDateTime now = LocalDateTime.now(clock);
            String json = JSON.writeValueAsString(places);
            guarded(ticket, () -> {
                repository.save(new VideoAnalysisResult(videoKey, sourceJobId, title, json, now));
                repository.deleteCreatedBefore(now.minus(window));
                return true;
            });
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("ProcessingJob {} 분석 결과 저장 실패 — 다음 공유는 새로 분석한다", sourceJobId, e);
        }
    }

    public void recordReused() {
        reusedCounter.increment();
    }

    private static Optional<ReusableAnalysis> toReusable(VideoAnalysisResult row) {
        List<StoredPlace> places;
        try {
            places = JSON.readValue(row.getResultJson(), STORED_PLACES);
        } catch (JsonProcessingException e) {
            log.warn("분석 결과 {} 읽기 실패 — 새로 분석한다", row.getId(), e);
            return Optional.empty();
        }
        if (places == null || places.isEmpty()) {
            return Optional.empty();
        }
        List<ExtractedPlace> extracted = new ArrayList<>();
        List<GeocodingResult> geocoded = new ArrayList<>();
        Map<Integer, String> branches = new HashMap<>();
        for (int i = 0; i < places.size(); i++) {
            StoredPlace p = places.get(i);
            extracted.add(new ExtractedPlace(p.name(), p.region(), p.category(), p.confidence(), p.dayNumber(),
                    p.orderInDay(), p.nameCandidates(), p.extractedAddress(), p.videoNotes()));
            geocoded.add(new GeocodingResult(p.latitude(), p.longitude(), p.matchedName(), p.phone(), p.address(),
                    p.roadAddress(), p.kakaoCategoryName(), p.kakaoPlaceUrl(), List.of()));
            if (p.nearbyBranch() != null) {
                branches.put(i, p.nearbyBranch());
            }
        }
        return Optional.of(new ReusableAnalysis(row.getSourceJobId(), row.getTitle(), extracted, geocoded, branches));
    }
}

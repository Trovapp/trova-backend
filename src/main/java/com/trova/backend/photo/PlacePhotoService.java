package com.trova.backend.photo;

import com.trova.backend.admin.AiDashboardService;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlacePhoto;
import com.trova.backend.entity.PlacePhotoSearch;
import com.trova.backend.limits.HeavyWorkLimiter;
import com.trova.backend.limits.HeavyWorkRejectedException;
import com.trova.backend.photo.GooglePlacePhotoClient.GooglePhotoRef;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 장소 상세의 사진 2~3장(T51). 부가 정보라 어떤 실패도 예외로 내보내지 않고 빈 목록을 준다 — 앱은 빈 목록이면 사진 칸을 숨긴다.
 *
 * - 국내(KoreaRegion): 카카오 이미지 검색 + 규칙 + Gemini로 고른 결과(링크만)를 저장하고 약 30일 동안 다시 검색하지 않는다.
 *   결과 없음은 짧게, 일시 실패(카카오·Gemini 실패, Gemini 하루 한도)는 더 짧게 저장한다. Gemini 한도에 닿으면 규칙만 통과한 결과를
 *   보여 주지 않고 숨긴다(보수적).
 * - 해외: 구글 장소 사진 2장. 약관상 서버에 저장하지 않고(앱 이미지 캐시만) 매번 받는다. 사진 파일 요청은 월 상한(기본 900) 안에서만,
 *   사용자별 장소 호출 한도(DailyQuotaService)도 함께 쓴다 — 구글을 부르는 다른 장소 API와 같은 규칙.
 * - 사진 전용 사용자별 하루 한도(PhotoDailyLimits)는 외부 호출이 일어날 때만(국내 새 검색, 해외 사진 파일) 깎는다.
 *   국내 새 검색은 영상 분석과 같이 쓰는 Gemini 하루 한도 중 사진용 몫 안에서만 돈다.
 * - 같은 장소 국내 검색이 동시에 들어오면 단일 JVM 안에서 한 번만 돈다(PlaceReviewService와 같은 방식, ADR 0027).
 * - 국내 새 검색(이미지 최대 12장 받기·줄이기 + Gemini)은 동시 처리 수를 제한한다(#593, ADR 0066). 자리가 없으면 전에 고른
 *   사진(갱신할 때가 지났어도)을 그대로 주고, 없으면 HeavyWorkRejectedException(503 + Retry-After)을 던진다. 저장된 결과를
 *   돌려주는 요청과 해외 구글 사진(이미지를 받지 않음)은 세지 않는다. 거절은 한도를 쓰지 않고 상태도 저장하지 않는다.
 *   대신 그 장소의 새 검색을 PhotoBackfillQueue에 넣어 뒤에서 한 번 해 둔다(사용자 결정 2026-12-03). 그 작업도 같은 자리를
 *   쓰되 기다리는 요청에 양보하고, 같은 한도(사용자·Gemini)를 지킨다. 뒤 작업이 찾는 중인 장소 요청은 기다리지 않고 거절한다.
 *   앱이 Retry-After 뒤에 다시 물으면 저장된 결과를 받는다.
 * - 자리를 받은 새 검색도 요청 스레드에서 하지 않는다(#603). 실행기(photoSearchExecutor)에서 끝까지 돌려 저장하고, 요청은
 *   그 검색과 같은 장소를 기다리는 요청 모두 requestWait(기본 2초)까지만 기다린다. 넘으면 503 + 짧은 Retry-After(기본 8초,
 *   검색이 곧 끝나므로) — 0.125 CPU에서 새 검색이 10초를 넘어 같은 장소 10개가 모두 앱 시간 초과(503 0건)였던 복제 몰림
 *   측정의 고침. 자리 없음 거절의 Retry-After(30초)는 그대로다.
 */
@Service
public class PlacePhotoService {

    private static final Logger log = LoggerFactory.getLogger(PlacePhotoService.class);
    static final int GOOGLE_PHOTO_COUNT = 2;
    static final int GOOGLE_MAX_WIDTH_PX = 1200;
    static final int MIN_PHOTOS = 2;
    static final int MAX_PHOTOS = 3;
    private static final Pattern GOOGLE_PHOTO_NAME = Pattern.compile("^places/[A-Za-z0-9_-]+/photos/[A-Za-z0-9_-]+$");

    private final PlacePhotoStore store;
    private final KakaoPhotoSelector kakaoPhotoSelector;
    private final GooglePlacePhotoClient googlePlacePhotoClient;
    private final GooglePhotoMonthlyCap googlePhotoMonthlyCap;
    private final DailyQuotaService dailyQuotaService;
    private final AiDashboardService aiDashboardService;
    private final ApiCallLogService apiCallLogService;
    private final PhotoDailyLimits photoLimits;
    private final HeavyWorkLimiter photoWorkLimiter;
    private final PhotoBackfillQueue backfill;
    private final long geminiDailyLimit;
    private final Duration foundTtl;
    private final Duration noneTtl;
    private final Duration retryTtl;
    private final Duration requestWait;
    private final Duration backfillWait;
    private final Executor searchExecutor;
    private final Clock clock;
    private final ConcurrentHashMap<Long, CompletableFuture<List<PhotoView>>> inFlight = new ConcurrentHashMap<>();

    /** 뒤에서 하는 새 검색이 자리를 기다리는 최대 시간. 못 얻으면 버린다(다음 거절 때 다시 넣는다). */
    static final Duration BACKFILL_WAIT = Duration.ofSeconds(30);

    @Autowired
    public PlacePhotoService(
            PlacePhotoStore store,
            KakaoPhotoSelector kakaoPhotoSelector,
            GooglePlacePhotoClient googlePlacePhotoClient,
            GooglePhotoMonthlyCap googlePhotoMonthlyCap,
            DailyQuotaService dailyQuotaService,
            AiDashboardService aiDashboardService,
            ApiCallLogService apiCallLogService,
            PhotoDailyLimits photoLimits,
            HeavyWorkLimiter photoWorkLimiter,
            PhotoBackfillQueue backfill,
            @Qualifier("photoSearchExecutor") Executor searchExecutor,
            @Value("${app.admin.dashboard.gemini-daily-limit:${app.gemini.daily-limit:450}}") long geminiDailyLimit,
            @Value("${app.photos.kakao-found-ttl-days:30}") long foundTtlDays,
            @Value("${app.photos.kakao-none-ttl-days:3}") long noneTtlDays,
            @Value("${app.photos.kakao-retry-ttl-minutes:60}") long retryTtlMinutes,
            @Value("${app.heavy-limits.photo.request-wait-ms:2000}") long requestWaitMs
    ) {
        this(store, kakaoPhotoSelector, googlePlacePhotoClient, googlePhotoMonthlyCap, dailyQuotaService,
                aiDashboardService, apiCallLogService, photoLimits, photoWorkLimiter, backfill, searchExecutor,
                geminiDailyLimit, Duration.ofDays(foundTtlDays), Duration.ofDays(noneTtlDays),
                Duration.ofMinutes(retryTtlMinutes), Duration.ofMillis(requestWaitMs), BACKFILL_WAIT,
                Clock.systemDefaultZone());
    }

    PlacePhotoService(
            PlacePhotoStore store, KakaoPhotoSelector kakaoPhotoSelector, GooglePlacePhotoClient googlePlacePhotoClient,
            GooglePhotoMonthlyCap googlePhotoMonthlyCap, DailyQuotaService dailyQuotaService,
            AiDashboardService aiDashboardService, ApiCallLogService apiCallLogService, PhotoDailyLimits photoLimits,
            HeavyWorkLimiter photoWorkLimiter, PhotoBackfillQueue backfill, Executor searchExecutor,
            long geminiDailyLimit, Duration foundTtl, Duration noneTtl, Duration retryTtl, Duration requestWait,
            Duration backfillWait, Clock clock
    ) {
        this.photoWorkLimiter = photoWorkLimiter;
        this.backfill = backfill;
        this.searchExecutor = searchExecutor;
        this.backfillWait = backfillWait;
        this.store = store;
        this.kakaoPhotoSelector = kakaoPhotoSelector;
        this.googlePlacePhotoClient = googlePlacePhotoClient;
        this.googlePhotoMonthlyCap = googlePhotoMonthlyCap;
        this.dailyQuotaService = dailyQuotaService;
        this.aiDashboardService = aiDashboardService;
        this.apiCallLogService = apiCallLogService;
        this.photoLimits = photoLimits;
        this.geminiDailyLimit = geminiDailyLimit;
        this.foundTtl = foundTtl;
        this.noneTtl = noneTtl;
        this.retryTtl = retryTtl;
        this.requestWait = requestWait;
        this.clock = clock;
    }

    /** 0~3장. 실패·없음·한도 초과는 모두 빈 목록. 동시 처리 상한에 닿았고 보여 줄 사진도 없으면 HeavyWorkRejectedException. */
    public List<PhotoView> photos(Long userId, Place place) {
        try {
            if (KoreaRegion.isDomestic(place.getAddress(), place.getLatitude(), place.getLongitude())) {
                return sharedKakaoPhotos(userId, place);
            }
            return googlePhotos(userId, place);
        } catch (HeavyWorkRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("장소 사진 조회 실패(placeId={}) — 사진 없이 반환합니다", place.getId(), e);
            return List.of();
        }
    }

    // ---- 국내: 카카오 + Gemini, 저장 후 재사용 ----

    private List<PhotoView> sharedKakaoPhotos(Long userId, Place place) {
        CompletableFuture<List<PhotoView>> own = new CompletableFuture<>();
        CompletableFuture<List<PhotoView>> existing = inFlight.putIfAbsent(place.getId(), own);
        if (existing != null) {
            if (existing instanceof BackfillFuture && !existing.isDone()) {
                // 뒤 작업이 찾는 중이면 요청 스레드를 그 작업이 끝날 때까지 붙잡지 않고 바로 거절한다
                // (ADR 0066 2항). Retry-After 뒤 다시 물으면 저장된 결과를 받는다.
                throw photoWorkLimiter.rejection(HeavyWorkLimiter.Reason.BACKFILL_RUNNING);
            }
            // 먼저 시작한 요청(또는 그 검색)의 결과를 같이 쓴다 — 같은 장소 새 검색은 한 번만 돈다.
            return awaitSearch(existing);
        }
        boolean handedOff = false;
        try {
            LocalDateTime now = LocalDateTime.now(clock);
            Optional<PlacePhotoSearch> search = store.findSearch(place.getId());
            if (search.isPresent() && isFresh(search.get(), now)) {
                List<PhotoView> stored = storedViews(place.getId(), search.get());
                own.complete(stored);
                return stored;
            }
            // 새 검색은 무겁다(이미지 받기·줄이기 + Gemini) — 한도를 쓰기 전에 자리부터 잡는다.
            HeavyWorkLimiter.Permit permit = photoWorkLimiter.tryAcquire();
            if (permit == null) {
                List<PhotoView> old = search.filter(s -> s.getStatus() == PlacePhotoSearch.Status.FOUND)
                        .map(s -> toViews(store.findPhotos(place.getId())))
                        .orElse(List.of());
                if (!old.isEmpty()) {
                    own.complete(old);
                    return old;
                }
                // 자리가 없어 거절 — 그 장소의 새 검색을 뒤에서 한 번 해 둔다(같은 장소 중복·상한 초과면 넣지 않음).
                // 자기 진행 중 표시를 먼저 지워야 한다. 남아 있으면 뒤 작업이 이 요청을 진행 중인 검색으로 보고 그냥 끝난다.
                HeavyWorkRejectedException rejected = photoWorkLimiter.rejection();
                own.completeExceptionally(rejected);
                inFlight.remove(place.getId(), own);
                backfill.offer(place.getId(), () -> backfillSearch(userId, place));
                throw rejected;
            }
            // 새 검색은 요청 스레드 밖에서 끝까지 돈다(#603). 요청은 requestWait만 기다리고, 넘으면 503 + Retry-After —
            // 0.125 CPU에서 검색이 10초를 넘어도 앱 시간 초과까지 묶이지 않는다. 결과는 저장돼 다시 물으면 바로 받는다.
            // 실행기 스레드 로그도 이 요청의 추적 정보(MDC)를 남기게 넘긴다.
            Map<String, String> mdc = MDC.getCopyOfContextMap();
            PhotoSearchTimings timings = new PhotoSearchTimings();
            try {
                searchExecutor.execute(() -> runSearch(permit, own, userId, place, search, now, mdc, timings));
                handedOff = true;
            } catch (RejectedExecutionException e) {
                permit.close();
                HeavyWorkRejectedException rejected = photoWorkLimiter.rejection(HeavyWorkLimiter.Reason.EXECUTOR_CLOSED);
                own.completeExceptionally(rejected);
                throw rejected;
            }
            return awaitSearch(own);
        } catch (RuntimeException | Error error) {
            if (!handedOff) {
                // 넘긴 뒤(기다리다 마감)에는 건드리지 않는다 — 검색이 끝나면 실행기가 결과를 알린다.
                own.completeExceptionally(error);
            }
            throw error;
        } finally {
            if (!handedOff) {
                inFlight.remove(place.getId(), own);
            }
        }
    }

    /**
     * 진행 중인 새 검색을 requestWait까지만 기다린다. 끝나지 않았으면 503 + 짧은 Retry-After(reason=wait_timeout으로 센다 —
     * 검색은 계속 돌아 저장하므로 앱은 곧 다시 물어 저장된 결과를 받는다, ADR 0066). 동시 처리 상한으로 거절됐으면 같이 거절하고,
     * 검색이 실패했으면 빈 목록(사진은 부가 정보). copy()에 마감을 건다 — 원본에 걸면 검색 결과까지 시간 초과로 바뀐다.
     */
    private List<PhotoView> awaitSearch(CompletableFuture<List<PhotoView>> search) {
        try {
            return search.copy()
                    .orTimeout(requestWait.toMillis(), TimeUnit.MILLISECONDS)
                    .join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof HeavyWorkRejectedException rejected) {
                throw rejected;
            }
            if (e.getCause() instanceof TimeoutException) {
                throw photoWorkLimiter.rejection(HeavyWorkLimiter.Reason.WAIT_TIMEOUT);
            }
            return List.of();
        } catch (CancellationException e) {
            return List.of();
        }
    }

    /**
     * 실행기 스레드: 자리를 쥔 채 새 검색을 끝까지 하고, 자리를 먼저 돌려준 뒤 결과를 알린다(기다리던 요청이 바로 다음 검색을 할 수
     * 있게). 검색이 예외로 끝나면 일시 실패(RETRY)를 저장한다 — 503을 받은 앱이 다시 물을 때 새 검색으로 한도를 또 쓰지 않게.
     * Error(OOM 등)는 ERROR로 남기고 결과를 실패로 알린 뒤 다시 던진다(삼키지 않음).
     */
    private void runSearch(HeavyWorkLimiter.Permit permit, CompletableFuture<List<PhotoView>> own, Long userId,
                           Place place, Optional<PlacePhotoSearch> search, LocalDateTime now, Map<String, String> mdc,
                           PhotoSearchTimings timings) {
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        setMdc(mdc);
        timings.markQueued();
        List<PhotoView> result = null;
        Throwable failure = null;
        try {
            result = newKakaoSearch(userId, place, search, now, timings);
        } catch (RuntimeException e) {
            log.warn("장소 사진 새 검색 실패(placeId={}) — 일시 실패로 저장하고 사진 없이 반환합니다", place.getId(), e);
            try {
                result = keepOldOrHide(place.getId(), search.orElse(null), now, "새 검색 예외");
            } catch (RuntimeException storeFailure) {
                log.warn("장소 사진 일시 실패 저장도 실패(placeId={})", place.getId(), storeFailure);
                failure = e;
            }
        } catch (Error e) {
            log.error("장소 사진 새 검색 중 Error(placeId={})", place.getId(), e);
            failure = e;
        } finally {
            permit.close();
            inFlight.remove(place.getId(), own);
            logTimings("새 검색", place.getId(), result, timings);
            setMdc(previousMdc);
        }
        if (failure == null) {
            own.complete(result);
            return;
        }
        own.completeExceptionally(failure);
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private static void setMdc(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }

    /** 뒤 작업이 가진 진행 중 표시 — 같은 장소 요청은 이것을 기다리지 않고 바로 거절받는다. */
    private static final class BackfillFuture extends CompletableFuture<List<PhotoView>> {
    }

    /**
     * 거절한 새 검색을 뒤에서 한다(PhotoBackfillQueue 작업자 스레드). 같은 자리를 backfillWait까지 잡으려 하되, 기다리는 요청이
     * 있으면 양보하므로(HeavyWorkLimiter.acquire) 사용자 요청보다 앞서지 않고 합쳐도 동시 처리 상한을 넘지 않는다.
     * 그사이 다른 요청이 찾아 뒀거나 찾는 중이면 하지 않는다.
     */
    private void backfillSearch(Long userId, Place place) {
        if (hasFreshResult(place.getId())) {
            return;
        }
        PhotoSearchTimings timings = new PhotoSearchTimings();
        HeavyWorkLimiter.Permit permit = photoWorkLimiter.acquire(backfillWait);
        if (permit == null) {
            log.info("사진 뒤에서 찾기: {}ms 안에 자리가 나지 않아 버립니다(placeId={})", backfillWait.toMillis(), place.getId());
            return;
        }
        timings.markQueued();
        try (permit) {
            CompletableFuture<List<PhotoView>> own = new BackfillFuture();
            if (inFlight.putIfAbsent(place.getId(), own) != null) {
                return;
            }
            List<PhotoView> result = null;
            try {
                LocalDateTime now = LocalDateTime.now(clock);
                Optional<PlacePhotoSearch> search = store.findSearch(place.getId());
                if (search.isPresent() && isFresh(search.get(), now)) {
                    own.complete(storedViews(place.getId(), search.get()));
                    return;
                }
                result = newKakaoSearch(userId, place, search, now, timings);
                own.complete(result);
            } catch (RuntimeException | Error error) {
                own.completeExceptionally(error);
                throw error;
            } finally {
                inFlight.remove(place.getId(), own);
                if (timings.count(PhotoSearchTimings.Stage.LIMITS) > 0) {
                    logTimings("뒤에서 찾기", place.getId(), result, timings);
                }
            }
        }
    }

    private boolean hasFreshResult(Long placeId) {
        Optional<PlacePhotoSearch> search = store.findSearch(placeId);
        return search.isPresent() && isFresh(search.get(), LocalDateTime.now(clock));
    }

    private List<PhotoView> storedViews(Long placeId, PlacePhotoSearch search) {
        return search.getStatus() == PlacePhotoSearch.Status.FOUND ? toViews(store.findPhotos(placeId)) : List.of();
    }

    private List<PhotoView> newKakaoSearch(Long userId, Place place, Optional<PlacePhotoSearch> search,
                                           LocalDateTime now, PhotoSearchTimings timings) {
        Optional<List<PhotoView>> stopped = timings.time(PhotoSearchTimings.Stage.LIMITS,
                () -> stopByLimits(userId, place, search, now));
        if (stopped.isPresent()) {
            return stopped.get();
        }
        KakaoPhotoSelector.Selection selection = kakaoPhotoSelector.select(place, timings);
        return timings.time(PhotoSearchTimings.Stage.SAVE, () -> saveSelection(place, search, now, selection));
    }

    /** 새 검색(저장 결과 없음·만료)일 때만 한도를 쓴다. 공유 한도(Gemini)를 먼저 보고, 사용자 한도는 마지막에 깎는다. 통과면 빈 값. */
    private Optional<List<PhotoView>> stopByLimits(Long userId, Place place, Optional<PlacePhotoSearch> search,
                                                   LocalDateTime now) {
        if (geminiLimitReached()) {
            return Optional.of(keepOldOrHide(place.getId(), search.orElse(null), now, "Gemini 하루 한도"));
        }
        if (!photoLimits.geminiHasRoom()) {
            return Optional.of(keepOldOrHide(place.getId(), search.orElse(null), now, "사진용 Gemini 하루 몫"));
        }
        if (!photoLimits.tryConsumeUser(userId)) {
            // 이 사용자만의 사정이라 장소 상태는 바꾸지 않는다. 전에 고른 사진이 있으면 그대로 보여 준다.
            return Optional.of(search.filter(s -> s.getStatus() == PlacePhotoSearch.Status.FOUND)
                    .map(s -> toViews(store.findPhotos(place.getId())))
                    .orElse(List.of()));
        }
        if (!photoLimits.tryReserveGemini()) {
            return Optional.of(keepOldOrHide(place.getId(), search.orElse(null), now, "사진용 Gemini 하루 몫"));
        }
        return Optional.empty();
    }

    private List<PhotoView> saveSelection(Place place, Optional<PlacePhotoSearch> search, LocalDateTime now,
                                          KakaoPhotoSelector.Selection selection) {
        switch (selection.outcome()) {
            case FOUND -> {
                List<PlacePhoto> rows = new ArrayList<>();
                List<KakaoImage> picked = selection.picked();
                for (int i = 0; i < picked.size() && i < MAX_PHOTOS; i++) {
                    KakaoImage image = picked.get(i);
                    rows.add(new PlacePhoto(place.getId(), PhotoView.KAKAO, image.imageUrl(), image.width(),
                            image.height(), image.docUrl(), image.displaySitename(), i, now));
                }
                store.replace(place.getId(), PlacePhotoSearch.Status.FOUND, now, selection.query(), null, rows);
                return toViews(rows);
            }
            case NONE -> {
                store.replace(place.getId(), PlacePhotoSearch.Status.NONE, now, selection.query(), selection.note(), List.of());
                return List.of();
            }
            default -> {
                return keepOldOrHide(place.getId(), search.orElse(null), now, selection.note());
            }
        }
    }

    /**
     * 새 검색 한 번의 단계별 시간을 한 줄로 남긴다(T83 원인 분석). traceId는 시작한 요청의 MDC에 있을 때만 찍힌다(지금 일반 요청은
     * 비어 있어 ApiErrors는 임의 값을 만든다) — 503 로그와는 placeId·시각으로 이어 본다.
     */
    private static void logTimings(String kind, Long placeId, List<PhotoView> result, PhotoSearchTimings timings) {
        log.info("장소 사진 {} 시간(placeId={}, 사진 {}장, traceId={}): {}", kind, placeId,
                result == null ? "-" : String.valueOf(result.size()), MDC.get("traceId"), timings.summary());
    }

    /**
     * 갱신하지 못했을 때 — 전에 고른 사진(이미 Gemini가 확인한 것)이 있으면 그대로 보여 주고 retryTtl 뒤에 다시 갱신한다.
     * 없으면 일시 실패(RETRY)로 짧게 저장해 숨긴다. 규칙만 통과한 사진을 대신 보여 주지 않는다.
     */
    private List<PhotoView> keepOldOrHide(Long placeId, PlacePhotoSearch previous, LocalDateTime now, String note) {
        if (previous != null && previous.getStatus() == PlacePhotoSearch.Status.FOUND) {
            List<PlacePhoto> old = store.findPhotos(placeId);
            if (old.size() >= MIN_PHOTOS) {
                store.touch(placeId, PlacePhotoSearch.Status.FOUND, now.minus(foundTtl).plus(retryTtl),
                        previous.getSearchQuery(), "갱신 실패: " + note);
                return toViews(old);
            }
        }
        store.replace(placeId, PlacePhotoSearch.Status.RETRY, now, previous == null ? null : previous.getSearchQuery(),
                note, List.of());
        return List.of();
    }

    private boolean isFresh(PlacePhotoSearch search, LocalDateTime now) {
        Duration ttl = switch (search.getStatus()) {
            case FOUND -> foundTtl;
            case NONE -> noneTtl;
            case RETRY -> retryTtl;
        };
        return search.getCheckedAt().plus(ttl).isAfter(now);
    }

    private boolean geminiLimitReached() {
        long used = aiDashboardService.geminiCallsSince(AiDashboardService.geminiDayStart());
        return used >= geminiDailyLimit;
    }

    private static List<PhotoView> toViews(List<PlacePhoto> rows) {
        if (rows.size() < MIN_PHOTOS) {
            return List.of();
        }
        return rows.stream()
                .limit(MAX_PHOTOS)
                .map(row -> new PhotoView(row.getUrl(), row.getWidth(), row.getHeight(), row.getSource(), null,
                        row.getLinkUrl(), row.getSiteName()))
                .toList();
    }

    // ---- 해외: 구글, 저장하지 않음 ----

    private List<PhotoView> googlePhotos(Long userId, Place place) {
        if (place.getGooglePlaceId() == null || place.getGooglePlaceId().isBlank()) {
            return List.of();
        }
        List<GooglePhotoRef> refs = googleCall("place-photos-list",
                () -> googlePlacePhotoClient.listPhotos(place.getGooglePlaceId()));
        if (refs == null) {
            return List.of();
        }
        List<GooglePhotoRef> usable = refs.stream()
                .filter(ref -> GOOGLE_PHOTO_NAME.matcher(ref.name()).matches())
                .limit(GOOGLE_PHOTO_COUNT)
                .toList();
        if (usable.size() < MIN_PHOTOS) {
            return List.of();
        }
        // 월 상한에 이미 닿았으면 사용자 한도를 깎지 않고 멈춘다. 사용자 한도는 확인 → 차감 순서로, 월 상한은 마지막에 잡는다.
        if (!googlePhotoMonthlyCap.hasRoom(usable.size())) {
            log.info("구글 사진 월 상한 도달 — 사진 칸을 숨깁니다(placeId={})", place.getId());
            return List.of();
        }
        if (!photoLimits.userHasRoom(userId)) {
            return List.of();
        }
        try {
            dailyQuotaService.consumePlaceCall(userId);
        } catch (DailyQuotaService.QuotaExceededException e) {
            return List.of();
        }
        if (!photoLimits.tryConsumeUser(userId)) {
            return List.of();
        }
        if (!googlePhotoMonthlyCap.tryReserve(usable.size())) {
            log.info("구글 사진 월 상한 도달 — 사진 칸을 숨깁니다(placeId={})", place.getId());
            return List.of();
        }
        List<PhotoView> photos = new ArrayList<>();
        for (GooglePhotoRef ref : usable) {
            String uri = googleCall("place-photo-media", () -> googlePlacePhotoClient.photoUri(ref.name(), GOOGLE_MAX_WIDTH_PX));
            if (uri == null || !uri.startsWith("https://")) {
                continue;
            }
            photos.add(new PhotoView(uri, scaledWidth(ref), scaledHeight(ref), PhotoView.GOOGLE, attribution(ref), null, null));
        }
        return photos.size() < MIN_PHOTOS ? List.of() : photos;
    }

    private <T> T googleCall(String operation, Supplier<T> call) {
        long start = System.currentTimeMillis();
        try {
            T result = call.get();
            apiCallLogService.record("google-places", operation, null, System.currentTimeMillis() - start,
                    true, null, null, null, null);
            return result;
        } catch (RuntimeException e) {
            apiCallLogService.record("google-places", operation, null, System.currentTimeMillis() - start,
                    false, e.getMessage(), null, null, null);
            log.warn("구글 사진 호출 실패({}): {}", operation, e.getMessage());
            return null;
        }
    }

    private static PhotoView.Attribution attribution(GooglePhotoRef ref) {
        if (ref.authors() == null || ref.authors().isEmpty() || ref.authors().get(0).displayName() == null) {
            return null;
        }
        GooglePlacePhotoClient.Author author = ref.authors().get(0);
        return new PhotoView.Attribution(author.displayName(), author.uri());
    }

    private static Integer scaledWidth(GooglePhotoRef ref) {
        if (ref.widthPx() == null) {
            return null;
        }
        return Math.min(ref.widthPx(), GOOGLE_MAX_WIDTH_PX);
    }

    private static Integer scaledHeight(GooglePhotoRef ref) {
        if (ref.widthPx() == null || ref.heightPx() == null || ref.widthPx() <= 0) {
            return ref.heightPx();
        }
        if (ref.widthPx() <= GOOGLE_MAX_WIDTH_PX) {
            return ref.heightPx();
        }
        return (int) Math.round((double) ref.heightPx() * GOOGLE_MAX_WIDTH_PX / ref.widthPx());
    }
}

package com.trova.backend.photo;

import com.trova.backend.admin.AiDashboardService;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlacePhoto;
import com.trova.backend.entity.PlacePhotoSearch;
import com.trova.backend.photo.GooglePlacePhotoClient.GooglePhotoRef;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
 * - 같은 장소 국내 검색이 동시에 들어오면 단일 JVM 안에서 한 번만 돈다(PlaceReviewService와 같은 방식, ADR 0027).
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
    private final long geminiDailyLimit;
    private final Duration foundTtl;
    private final Duration noneTtl;
    private final Duration retryTtl;
    private final Clock clock;
    private final ConcurrentHashMap<Long, CompletableFuture<List<PhotoView>>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public PlacePhotoService(
            PlacePhotoStore store,
            KakaoPhotoSelector kakaoPhotoSelector,
            GooglePlacePhotoClient googlePlacePhotoClient,
            GooglePhotoMonthlyCap googlePhotoMonthlyCap,
            DailyQuotaService dailyQuotaService,
            AiDashboardService aiDashboardService,
            ApiCallLogService apiCallLogService,
            @Value("${app.admin.dashboard.gemini-daily-limit:1000}") long geminiDailyLimit,
            @Value("${app.photos.kakao-found-ttl-days:30}") long foundTtlDays,
            @Value("${app.photos.kakao-none-ttl-days:3}") long noneTtlDays,
            @Value("${app.photos.kakao-retry-ttl-minutes:60}") long retryTtlMinutes
    ) {
        this(store, kakaoPhotoSelector, googlePlacePhotoClient, googlePhotoMonthlyCap, dailyQuotaService,
                aiDashboardService, apiCallLogService, geminiDailyLimit, Duration.ofDays(foundTtlDays),
                Duration.ofDays(noneTtlDays), Duration.ofMinutes(retryTtlMinutes), Clock.systemDefaultZone());
    }

    PlacePhotoService(
            PlacePhotoStore store, KakaoPhotoSelector kakaoPhotoSelector, GooglePlacePhotoClient googlePlacePhotoClient,
            GooglePhotoMonthlyCap googlePhotoMonthlyCap, DailyQuotaService dailyQuotaService,
            AiDashboardService aiDashboardService, ApiCallLogService apiCallLogService, long geminiDailyLimit,
            Duration foundTtl, Duration noneTtl, Duration retryTtl, Clock clock
    ) {
        this.store = store;
        this.kakaoPhotoSelector = kakaoPhotoSelector;
        this.googlePlacePhotoClient = googlePlacePhotoClient;
        this.googlePhotoMonthlyCap = googlePhotoMonthlyCap;
        this.dailyQuotaService = dailyQuotaService;
        this.aiDashboardService = aiDashboardService;
        this.apiCallLogService = apiCallLogService;
        this.geminiDailyLimit = geminiDailyLimit;
        this.foundTtl = foundTtl;
        this.noneTtl = noneTtl;
        this.retryTtl = retryTtl;
        this.clock = clock;
    }

    /** 0~3장. 실패·없음·한도 초과는 모두 빈 목록. */
    public List<PhotoView> photos(Long userId, Place place) {
        try {
            if (KoreaRegion.isDomestic(place.getAddress(), place.getLatitude(), place.getLongitude())) {
                return sharedKakaoPhotos(place);
            }
            return googlePhotos(userId, place);
        } catch (RuntimeException e) {
            log.warn("장소 사진 조회 실패(placeId={}) — 사진 없이 반환합니다", place.getId(), e);
            return List.of();
        }
    }

    // ---- 국내: 카카오 + Gemini, 저장 후 재사용 ----

    private List<PhotoView> sharedKakaoPhotos(Place place) {
        CompletableFuture<List<PhotoView>> own = new CompletableFuture<>();
        CompletableFuture<List<PhotoView>> existing = inFlight.putIfAbsent(place.getId(), own);
        if (existing != null) {
            // 먼저 시작한 요청의 결과를 같이 쓴다. 그 요청이 실패했으면 빈 목록(사진은 부가 정보).
            return existing.exceptionally(error -> List.of()).join();
        }
        try {
            List<PhotoView> result = kakaoPhotos(place);
            own.complete(result);
            return result;
        } catch (RuntimeException | Error error) {
            own.completeExceptionally(error);
            throw error;
        } finally {
            inFlight.remove(place.getId(), own);
        }
    }

    private List<PhotoView> kakaoPhotos(Place place) {
        LocalDateTime now = LocalDateTime.now(clock);
        Optional<PlacePhotoSearch> search = store.findSearch(place.getId());
        if (search.isPresent() && isFresh(search.get(), now)) {
            return search.get().getStatus() == PlacePhotoSearch.Status.FOUND
                    ? toViews(store.findPhotos(place.getId()))
                    : List.of();
        }

        if (geminiLimitReached()) {
            return keepOldOrHide(place.getId(), search.orElse(null), now, "Gemini 하루 한도");
        }
        KakaoPhotoSelector.Selection selection = kakaoPhotoSelector.select(place);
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
        try {
            dailyQuotaService.consumePlaceCall(userId);
        } catch (DailyQuotaService.QuotaExceededException e) {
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

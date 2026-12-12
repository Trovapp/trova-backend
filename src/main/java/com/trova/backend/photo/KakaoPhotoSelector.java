package com.trova.backend.photo;

import com.trova.backend.entity.Place;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.service.ApiCallLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/**
 * 국내 장소 사진 고르기(T51) — 검색어 만들기 → 카카오 이미지 검색 → 규칙 → 앱에서 뜨는지 받아 보기 → Gemini 한 번.
 * 받기는 몇 장 앞서 겹쳐 하고 결과는 순서대로 쓴다(T86, FETCH_AHEAD). 시간 기록의 "이미지 받기"는 검색 스레드가 받기 결과를
 * 기다린 시간(장마다 1회)이다.
 * DB는 건드리지 않는다(저장·재사용은 PlacePhotoService). 확인 표를 만들 수 있게 단계별 판단(trace)을 함께 돌려준다.
 */
@Component
public class KakaoPhotoSelector {

    private static final Logger log = LoggerFactory.getLogger(KakaoPhotoSelector.class);
    static final int SEARCH_SIZE = 30;
    static final int MAX_GEMINI_CANDIDATES = 8;
    static final int MAX_FETCH_TRIES = 12;
    static final int MIN_PHOTOS = 2;
    /**
     * 원본을 몇 장 앞서 받아 두나(지금 쓰는 장 포함, T86). 받기는 네트워크 대기라 겹치면 검색 1건 받기 시간이 줄고,
     * 디코딩·줄이기는 그대로 검색 스레드에서 한 장씩 한다. 받아 둔 원본은 많아야 이만큼(최대 4MiB씩)이라 힙 상한을 지킨다.
     */
    static final int FETCH_AHEAD = 4;
    private static final int NAME_MATCH_RADIUS_METERS = 300;
    /** 받기 전용 가상 스레드 — 받기는 HttpClient 응답을 기다리기만 하므로 플랫폼 스레드를 잡지 않는다. */
    private static final Executor FETCH_EXECUTOR = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("photo-fetch-", 0).factory());

    public enum Outcome { FOUND, NONE, FAILED }

    /** 후보 한 장의 판단(확인 표용). reason이 null이면 최종 선택. */
    public record Judged(KakaoImage image, String reason) {
    }

    public record Selection(Outcome outcome, String query, List<KakaoImage> picked, List<Judged> trace, String note) {
    }

    private final KakaoLocalApiClient kakaoLocalApiClient;
    private final KakaoImageSearchClient kakaoImageSearchClient;
    private final ImageFetcher imageFetcher;
    private final GeminiPhotoPicker geminiPhotoPicker;
    private final ApiCallLogService apiCallLogService;
    private final Executor fetchExecutor;
    private final int fetchAhead;

    public KakaoPhotoSelector(
            KakaoLocalApiClient kakaoLocalApiClient,
            KakaoImageSearchClient kakaoImageSearchClient,
            ImageFetcher imageFetcher,
            GeminiPhotoPicker geminiPhotoPicker,
            ApiCallLogService apiCallLogService
    ) {
        this(kakaoLocalApiClient, kakaoImageSearchClient, imageFetcher, geminiPhotoPicker, apiCallLogService,
                FETCH_EXECUTOR, FETCH_AHEAD);
    }

    @Autowired
    public KakaoPhotoSelector(
            KakaoLocalApiClient kakaoLocalApiClient,
            KakaoImageSearchClient kakaoImageSearchClient,
            ImageFetcher imageFetcher,
            GeminiPhotoPicker geminiPhotoPicker,
            ApiCallLogService apiCallLogService,
            @Value("${app.photos.kakao-fetch-ahead:" + FETCH_AHEAD + "}") int fetchAhead
    ) {
        this(kakaoLocalApiClient, kakaoImageSearchClient, imageFetcher, geminiPhotoPicker, apiCallLogService,
                FETCH_EXECUTOR, fetchAhead);
    }

    /** 시험용: fetchExecutor = Runnable::run, fetchAhead = 1이면 예전처럼 검색 스레드에서 한 장씩 받는다. */
    KakaoPhotoSelector(
            KakaoLocalApiClient kakaoLocalApiClient,
            KakaoImageSearchClient kakaoImageSearchClient,
            ImageFetcher imageFetcher,
            GeminiPhotoPicker geminiPhotoPicker,
            ApiCallLogService apiCallLogService,
            Executor fetchExecutor,
            int fetchAhead
    ) {
        this.kakaoLocalApiClient = kakaoLocalApiClient;
        this.kakaoImageSearchClient = kakaoImageSearchClient;
        this.imageFetcher = imageFetcher;
        this.geminiPhotoPicker = geminiPhotoPicker;
        this.apiCallLogService = apiCallLogService;
        this.fetchExecutor = fetchExecutor;
        this.fetchAhead = Math.max(1, fetchAhead);
    }

    public Selection select(Place place) {
        return select(place, new PhotoSearchTimings());
    }

    /** 단계별 시간(이름 보정·이미지 검색·받기·줄이기·Gemini)을 timings에 더한다(T83 원인 분석). */
    public Selection select(Place place, PhotoSearchTimings timings) {
        List<Judged> trace = new ArrayList<>();
        PlaceQuery placeQuery = timings.time(PhotoSearchTimings.Stage.NAME, () -> buildQuery(place));
        String query = placeQuery.query();

        List<KakaoImage> images;
        long start = System.currentTimeMillis();
        try {
            images = timings.time(PhotoSearchTimings.Stage.IMAGE_SEARCH,
                    () -> kakaoImageSearchClient.search(query, SEARCH_SIZE));
            apiCallLogService.record("kakao", "image-search", null, System.currentTimeMillis() - start,
                    true, null, null, null, null);
        } catch (Exception e) {
            apiCallLogService.record("kakao", "image-search", null, System.currentTimeMillis() - start,
                    false, e.getMessage(), null, null, null);
            log.warn("카카오 이미지 검색 실패(placeId={}): {}", place.getId(), e.getMessage());
            return new Selection(Outcome.FAILED, query, List.of(), trace, "카카오 검색 실패");
        }
        if (images == null || images.isEmpty()) {
            return new Selection(Outcome.NONE, query, List.of(), trace, "검색 결과 없음");
        }

        PhotoCandidateRules.Result ruled = PhotoCandidateRules.apply(images);
        ruled.rejected().forEach(r -> trace.add(new Judged(r.image(), "규칙: " + r.reason())));

        List<KakaoImage> candidates = new ArrayList<>();
        List<byte[]> smallImages = new ArrayList<>();
        int tries = 0;
        int transientFailures = 0;
        List<KakaoImage> kept = ruled.kept();
        try (OrderedFetches fetches = new OrderedFetches(kept, Math.min(kept.size(), MAX_FETCH_TRIES))) {
            for (KakaoImage image : kept) {
                if (candidates.size() >= MAX_GEMINI_CANDIDATES || tries >= MAX_FETCH_TRIES) {
                    trace.add(new Judged(image, "후보 수 상한으로 보지 않음"));
                    continue;
                }
                // 상한에 닿기 전까지는 앞에서부터 빠짐없이 보므로 tries번째 장 = kept의 (tries)번 자리.
                int position = tries++;
                ImageFetcher.Result original = timings.time(PhotoSearchTimings.Stage.FETCH,
                        () -> fetches.take(position));
                if (original.status() == ImageFetcher.Status.FAILED) {
                    transientFailures++;
                    trace.add(new Judged(image, "받기 일시 실패(시간 초과·연결 오류)"));
                    continue;
                }
                if (!original.isOk()) {
                    trace.add(new Judged(image, "앱에서 안 뜸(핫링크 차단·이미지 아님)"));
                    continue;
                }
                Optional<byte[]> small = timings.time(PhotoSearchTimings.Stage.DOWNSCALE,
                                () -> ImageDownscaler.toSmallJpeg(original.bytes()))
                        .or(() -> thumbnail(image, timings));
                if (small.isEmpty()) {
                    trace.add(new Judged(image, "이미지를 읽지 못함"));
                    continue;
                }
                candidates.add(image);
                smallImages.add(small.get());
            }
        }
        if (candidates.size() < MIN_PHOTOS) {
            if (transientFailures > 0) {
                // 받기 일시 실패 때문에 모자랄 수 있다 — 결과 없음으로 저장하면 갱신 때 기존 사진을 지운다. 일시 실패로 보낸다.
                return new Selection(Outcome.FAILED, query, List.of(), trace,
                        "이미지 받기 일시 실패 " + transientFailures + "장(후보 " + candidates.size() + "장)");
            }
            return new Selection(Outcome.NONE, query, List.of(), trace, "규칙 뒤 후보 " + candidates.size() + "장");
        }

        Optional<GeminiPhotoPicker.Picks> picks = timings.time(PhotoSearchTimings.Stage.GEMINI,
                () -> geminiPhotoPicker.pick(
                        new GeminiPhotoPicker.PlaceInfo(placeQuery.displayName(), place.getCategory(), placeQuery.address()),
                        smallImages));
        if (picks.isEmpty()) {
            candidates.forEach(c -> trace.add(new Judged(c, "Gemini 실패로 보류")));
            return new Selection(Outcome.FAILED, query, List.of(), trace, "Gemini 실패");
        }
        List<KakaoImage> picked = new ArrayList<>();
        for (int index : picks.get().picks()) {
            picked.add(candidates.get(index));
        }
        for (int i = 0; i < candidates.size(); i++) {
            KakaoImage candidate = candidates.get(i);
            String reason = picks.get().reasons().getOrDefault(i, "");
            if (picked.contains(candidate)) {
                trace.add(new Judged(candidate, null));
            } else {
                trace.add(new Judged(candidate, "Gemini: " + (reason.isBlank() ? "고르지 않음" : reason)));
            }
        }
        if (picked.size() < MIN_PHOTOS) {
            return new Selection(Outcome.NONE, query, List.of(), trace, "Gemini가 " + picked.size() + "장만 고름");
        }
        return new Selection(Outcome.FOUND, query, picked, trace, null);
    }

    private Optional<byte[]> thumbnail(KakaoImage image, PhotoSearchTimings timings) {
        ImageFetcher.Result result = timings.time(PhotoSearchTimings.Stage.FETCH,
                () -> imageFetcher.fetch(image.thumbnailUrl()));
        return result.isOk() ? Optional.of(result.bytes()) : Optional.empty();
    }

    /**
     * 원본 받기를 몇 장 앞서 시작해 두고 kept 순서대로 꺼낸다(T86). take(i)는 i부터 fetchAhead장(받는 장 수 상한 안)이 시작됐는지
     * 확인한 뒤 i의 결과를 기다린다 — 결과를 쓰는 순서·판단은 차례로 받을 때와 같고, 겹치는 것은 네트워크 대기뿐이다.
     * 닫을 때 꺼내지 않은 받기는 끊는다(후보가 다 찼거나 예외로 끝난 경우). 검색 스레드 하나에서만 쓴다.
     */
    private final class OrderedFetches implements AutoCloseable {

        private final List<KakaoImage> images;
        private final int limit;
        private final List<FutureTask<ImageFetcher.Result>> tasks = new ArrayList<>();

        OrderedFetches(List<KakaoImage> images, int limit) {
            this.images = images;
            this.limit = limit;
        }

        ImageFetcher.Result take(int position) {
            int until = Math.min(limit, position + fetchAhead);
            while (tasks.size() < until) {
                String url = images.get(tasks.size()).imageUrl();
                FutureTask<ImageFetcher.Result> task = new FutureTask<>(() -> imageFetcher.fetch(url));
                tasks.add(task);
                fetchExecutor.execute(task);
            }
            try {
                return tasks.get(position).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ImageFetcher.Result.failed();
            } catch (ExecutionException e) {
                // 차례로 받을 때처럼 받기의 예외·Error를 그대로 밖으로 보낸다(PlacePhotoService가 자리 반납·일시 실패 처리).
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(cause);
            }
        }

        @Override
        public void close() {
            for (FutureTask<ImageFetcher.Result> task : tasks) {
                task.cancel(true);
            }
        }
    }

    record PlaceQuery(String query, String displayName, String address) {
    }

    /**
     * 이미지 검색 결과에는 제목이 없어 검색어가 정확해야 한다 — 장소명 + 동네. 좌표가 있으면 카카오 로컬 키워드 검색(반경 300m)으로
     * 이름이 맞는 곳의 정식 이름과 지번 주소의 동을 쓴다. 못 찾으면 구글 이름 + 주소의 시·군·구.
     */
    PlaceQuery buildQuery(Place place) {
        String name = place.getName().strip();
        KakaoKeywordSearchResponse.Document match = null;
        if (place.getLatitude() != null && place.getLongitude() != null) {
            try {
                KakaoKeywordSearchResponse response = kakaoLocalApiClient.searchKeywordNear(
                        name, place.getLongitude(), place.getLatitude(), NAME_MATCH_RADIUS_METERS);
                match = bestNameMatch(name, response == null ? null : response.documents());
            } catch (Exception e) {
                log.info("카카오 로컬 이름 보정 실패(placeId={}): {}", place.getId(), e.getMessage());
            }
        }
        if (match != null) {
            String area = areaToken(match.addressName());
            String canonical = match.placeName().strip();
            String address = match.roadAddressName() != null && !match.roadAddressName().isBlank()
                    ? match.roadAddressName() : match.addressName();
            return new PlaceQuery(join(canonical, area), canonical, address);
        }
        return new PlaceQuery(join(name, areaToken(withoutCountry(place.getAddress()))), name, place.getAddress());
    }

    static KakaoKeywordSearchResponse.Document bestNameMatch(String name, List<KakaoKeywordSearchResponse.Document> docs) {
        if (docs == null) {
            return null;
        }
        String target = normalize(name);
        for (KakaoKeywordSearchResponse.Document doc : docs) {
            if (doc.placeName() == null) {
                continue;
            }
            String candidate = normalize(doc.placeName());
            if (!candidate.isEmpty() && (candidate.contains(target) || target.contains(candidate))) {
                return doc;
            }
        }
        return null;
    }

    /** "서울 마포구 연남동 223-14" → "연남동", 동이 없으면 시·군·구. */
    static String areaToken(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        String[] tokens = address.strip().split("\\s+");
        for (int i = 1; i < tokens.length; i++) {
            if (tokens[i].matches(".*[0-9가-힣](동|읍|면|가)$")) {
                return tokens[i];
            }
        }
        for (int i = 1; i < tokens.length; i++) {
            if (tokens[i].matches(".*[가-힣](구|군|시)$")) {
                return tokens[i];
            }
        }
        return tokens.length > 1 ? tokens[1] : null;
    }

    private static String withoutCountry(String address) {
        if (address == null) {
            return null;
        }
        String trimmed = address.strip();
        return trimmed.startsWith("대한민국") ? trimmed.substring("대한민국".length()).strip() : trimmed;
    }

    private static String join(String name, String area) {
        if (area == null || area.isBlank() || name.contains(area)) {
            return name;
        }
        return name + " " + area;
    }

    private static String normalize(String text) {
        return text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}

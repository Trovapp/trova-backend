package com.trova.backend.photo;

import com.trova.backend.admin.AiDashboardService;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlacePhotoSearch;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.limits.HeavyWorkLimiter;
import com.trova.backend.limits.HeavyWorkRejectedException;
import com.trova.backend.photo.GooglePlacePhotoClient.Author;
import com.trova.backend.photo.GooglePlacePhotoClient.GooglePhotoRef;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.planner.GeminiJsonClient;
import com.trova.backend.limits.UsageCounter;
import com.trova.backend.repository.PhotoApiUsageRepository;
import com.trova.backend.repository.PlacePhotoRepository;
import com.trova.backend.repository.PlacePhotoSearchRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class PlacePhotoServiceTest {

    @Autowired
    private PlaceRepository placeRepository;
    @Autowired
    private PlacePhotoStore store;
    @Autowired
    private PlacePhotoRepository photoRepository;
    @Autowired
    private PlacePhotoSearchRepository searchRepository;
    @Autowired
    private PhotoApiUsageRepository usageRepository;
    @Autowired
    private UsageCounter counter;
    @Autowired
    private AiDashboardService aiDashboardService;
    @Autowired
    private ApiCallLogService apiCallLogService;

    private final KakaoLocalApiClient kakaoLocal = mock(KakaoLocalApiClient.class);
    private final KakaoImageSearchClient kakaoImages = mock(KakaoImageSearchClient.class);
    private final ImageFetcher imageFetcher = mock(ImageFetcher.class);
    private final GeminiJsonClient gemini = mock(GeminiJsonClient.class);
    private final GooglePlacePhotoClient google = mock(GooglePlacePhotoClient.class);
    private final DailyQuotaService dailyQuota = mock(DailyQuotaService.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T03:00:00Z"));
    private final List<Long> createdPlaces = new ArrayList<>();
    private static final byte[] JPEG = jpeg();
    private HeavyWorkLimiter limiter = limiter(10);
    /** 백그라운드 대기열의 실행기 — 테스트가 runBackfill()로 직접 돌린다. */
    private final List<Runnable> backfillTasks = new ArrayList<>();
    private PhotoBackfillQueue backfill = backfill(4);
    private Duration backfillWait = Duration.ofSeconds(5);
    /** 요청이 시작한 새 검색을 돌리는 실행기(운영의 photoSearchExecutor 자리). */
    private final ExecutorService searchExecutor = Executors.newCachedThreadPool();

    private PhotoBackfillQueue backfill(int capacity) {
        return new PhotoBackfillQueue(capacity, backfillTasks::add, new SimpleMeterRegistry());
    }

    private void runBackfill() {
        List<Runnable> tasks = new ArrayList<>(backfillTasks);
        backfillTasks.clear();
        tasks.forEach(Runnable::run);
    }

    private static HeavyWorkLimiter limiter(int maxConcurrent) {
        return new HeavyWorkLimiter("photo", maxConcurrent, Duration.ofMillis(20), 10, new SimpleMeterRegistry());
    }

    @BeforeEach
    void setUp() {
        usageRepository.deleteAll();
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        when(imageFetcher.fetch(anyString())).thenReturn(ImageFetcher.Result.ok(JPEG));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        searchExecutor.shutdownNow();
        searchExecutor.awaitTermination(5, TimeUnit.SECONDS);
        for (Long id : createdPlaces) {
            photoRepository.findByPlaceIdOrderByPositionAsc(id).forEach(photoRepository::delete);
            searchRepository.deleteById(id);
            placeRepository.deleteById(id);
        }
        usageRepository.deleteAll();
    }

    private PlacePhotoService service(long geminiDailyLimit, int googleCap) {
        return service(geminiDailyLimit, googleCap, 1_000, 1_000, Duration.ofSeconds(30));
    }

    private PlacePhotoService service(long geminiDailyLimit, int googleCap, int userDailyLimit, int geminiShare,
                                      Duration requestWait) {
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("Asia/Seoul");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        KakaoPhotoSelector selector = new KakaoPhotoSelector(kakaoLocal, kakaoImages, imageFetcher,
                new GeminiPhotoPicker(gemini), apiCallLogService);
        GooglePhotoMonthlyCap cap = new GooglePhotoMonthlyCap(counter, googleCap, clock);
        PhotoDailyLimits limits = new PhotoDailyLimits(counter, userDailyLimit, geminiShare, clock);
        return new PlacePhotoService(store, selector, google, cap, dailyQuota, aiDashboardService, apiCallLogService,
                limits, limiter, backfill, searchExecutor, geminiDailyLimit, Duration.ofDays(30), Duration.ofDays(3),
                Duration.ofMinutes(60), requestWait, backfillWait, clock);
    }

    private PlacePhotoService service() {
        return service(1_000_000, 900);
    }

    private Place domesticPlace(String googleId) {
        Place place = placeRepository.save(new Place(googleId, "연남토마 연남점", "restaurant", 4.5, 10, null,
                37.5627, 126.9236, "대한민국 서울특별시 마포구 동교로46길 25"));
        createdPlaces.add(place.getId());
        return place;
    }

    private Place overseasPlace(String googleId) {
        Place place = placeRepository.save(new Place(googleId, "이치란 텐진", "restaurant", 4.4, 100, null,
                33.5911, 130.3990, "일본 후쿠오카현 후쿠오카시 주오구 텐진 2-1"));
        createdPlaces.add(place.getId());
        return place;
    }

    private static List<KakaoImage> kakaoResults(int count) {
        List<KakaoImage> images = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            images.add(new KakaoImage("blog", "https://search1.kakaocdn.net/argon/130x130_85_c/t" + i,
                    "https://img.example.com/photo" + i + ".jpg", 800, 600, "티스토리", "https://blog.example.com/post" + i));
        }
        return images;
    }

    private void geminiPicks(String json) {
        when(gemini.generateJson(anyString(), anyList(), anyString())).thenReturn(Optional.of(json));
    }

    @Test
    void 국내_장소는_걸러진_카카오_사진과_원본_글_링크를_준다() {
        Place place = domesticPlace("photo-domestic-1");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(5));
        geminiPicks("{\"picks\":[2,0,4,1],\"reasons\":{\"3\":\"다른 가게\"}}");

        List<PhotoView> photos = service().photos(1L, place);

        assertThat(photos).hasSize(3);
        assertThat(photos).extracting(PhotoView::url).containsExactly(
                "https://img.example.com/photo2.jpg", "https://img.example.com/photo0.jpg", "https://img.example.com/photo4.jpg");
        assertThat(photos.get(0).source()).isEqualTo("KAKAO");
        assertThat(photos.get(0).linkUrl()).isEqualTo("https://blog.example.com/post2");
        assertThat(photos.get(0).siteName()).isEqualTo("티스토리");
        assertThat(photos.get(0).attribution()).isNull();
        verify(google, never()).listPhotos(anyString());
    }

    @Test
    void 저장된_결과가_있으면_카카오와_Gemini를_다시_부르지_않는다() {
        Place place = domesticPlace("photo-domestic-2");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();

        List<PhotoView> first = service.photos(1L, place);
        now.set(now.get().plus(Duration.ofDays(29)));
        List<PhotoView> again = service.photos(2L, place);

        assertThat(again).isEqualTo(first).hasSize(2);
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        verify(gemini, times(1)).generateJson(anyString(), anyList(), anyString());
    }

    @Test
    void 약_30일이_지나면_다음_조회_때_다시_검색해_갱신한다() {
        Place place = domesticPlace("photo-domestic-3");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        service.photos(1L, place);

        now.set(now.get().plus(Duration.ofDays(31)));
        geminiPicks("{\"picks\":[3,2]}");
        List<PhotoView> refreshed = service.photos(1L, place);

        assertThat(refreshed).extracting(PhotoView::url)
                .containsExactly("https://img.example.com/photo3.jpg", "https://img.example.com/photo2.jpg");
        verify(kakaoImages, times(2)).search(anyString(), anyInt());
        assertThat(photoRepository.findByPlaceIdOrderByPositionAsc(place.getId())).hasSize(2);
    }

    @Test
    void 검색_결과_없음도_저장해_짧은_기간_동안_다시_검색하지_않는다() {
        Place place = domesticPlace("photo-domestic-4");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(List.of());
        PlacePhotoService service = service();

        assertThat(service.photos(1L, place)).isEmpty();
        assertThat(service.photos(1L, place)).isEmpty();

        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.NONE);
        verify(kakaoImages, times(1)).search(anyString(), anyInt());

        now.set(now.get().plus(Duration.ofDays(4)));
        service.photos(1L, place);
        verify(kakaoImages, times(2)).search(anyString(), anyInt());
    }

    @Test
    void Gemini가_2장_미만을_고르면_빈_배열이고_결과_없음으로_저장한다() {
        Place place = domesticPlace("photo-domestic-5");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(5));
        geminiPicks("{\"picks\":[1]}");

        assertThat(service().photos(1L, place)).isEmpty();
        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.NONE);
        assertThat(photoRepository.findByPlaceIdOrderByPositionAsc(place.getId())).isEmpty();
    }

    @Test
    void 규칙을_통과한_후보가_2장_미만이면_Gemini를_부르지_않고_빈_배열() {
        Place place = domesticPlace("photo-domestic-6");
        List<KakaoImage> images = new ArrayList<>(kakaoResults(1));
        images.add(new KakaoImage("blog", "t", "https://img.example.com/small.jpg", 120, 90, "블로그", "https://b/1"));
        images.add(new KakaoImage("blog", "t2", "https://shopping.example.com/x.jpg", 800, 600, "쇼핑", "https://shopping.example.com/1"));
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(images);

        assertThat(service().photos(1L, place)).isEmpty();
        verify(gemini, never()).generateJson(anyString(), anyList(), anyString());
    }

    @Test
    void 앱에서_뜨지_않는_주소는_후보에서_뺀다() {
        Place place = domesticPlace("photo-domestic-7");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(3));
        when(imageFetcher.fetch("https://img.example.com/photo0.jpg")).thenReturn(ImageFetcher.Result.rejected());
        geminiPicks("{\"picks\":[0,1]}");

        List<PhotoView> photos = service().photos(1L, place);

        assertThat(photos).extracting(PhotoView::url)
                .containsExactly("https://img.example.com/photo1.jpg", "https://img.example.com/photo2.jpg");
    }

    @Test
    void Gemini_하루_한도에_닿으면_규칙만_통과한_결과를_주지_않고_빈_배열() {
        Place place = domesticPlace("photo-domestic-8");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(5));

        assertThat(service(0, 900).photos(1L, place)).isEmpty();

        verify(kakaoImages, never()).search(anyString(), anyInt());
        verify(gemini, never()).generateJson(anyString(), anyList(), anyString());
        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.RETRY);
    }

    @Test
    void Gemini_호출이_실패하면_빈_배열이고_1시간_뒤_다시_시도한다() {
        Place place = domesticPlace("photo-domestic-9");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(5));
        when(gemini.generateJson(anyString(), anyList(), anyString())).thenReturn(Optional.empty());
        PlacePhotoService service = service();

        assertThat(service.photos(1L, place)).isEmpty();
        assertThat(service.photos(1L, place)).isEmpty();
        verify(gemini, times(1)).generateJson(anyString(), anyList(), anyString());

        now.set(now.get().plus(Duration.ofMinutes(61)));
        geminiPicks("{\"picks\":[0,1]}");
        assertThat(service.photos(1L, place)).hasSize(2);
    }

    @Test
    void 갱신이_실패하면_전에_고른_사진을_계속_보여_준다() {
        Place place = domesticPlace("photo-domestic-10");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        List<PhotoView> first = service.photos(1L, place);

        now.set(now.get().plus(Duration.ofDays(31)));
        when(kakaoImages.search(anyString(), anyInt())).thenThrow(new IllegalStateException("kakao down"));

        assertThat(service.photos(1L, place)).isEqualTo(first);
    }

    @Test
    void 카카오_검색이_실패하면_빈_배열() {
        Place place = domesticPlace("photo-domestic-11");
        when(kakaoImages.search(anyString(), anyInt())).thenThrow(new IllegalStateException("kakao 500"));

        assertThat(service().photos(1L, place)).isEmpty();
        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.RETRY);
    }

    @Test
    void 카카오_로컬로_정식_이름과_동을_찾아_검색어를_만든다() {
        Place place = domesticPlace("photo-domestic-12");
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document("다른가게", "126.9", "37.5", null,
                                "서울 마포구 동교동 1", null, null, null),
                        new KakaoKeywordSearchResponse.Document("연남토마 연남점", "126.9", "37.5", null,
                                "서울 마포구 연남동 223-14", "서울 마포구 동교로46길 25", null, null))));
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(List.of());

        service().photos(1L, place);

        verify(kakaoImages).search("연남토마 연남점 연남동", KakaoPhotoSelector.SEARCH_SIZE);
    }

    @Test
    void 갱신이_실패하면_60분_동안은_다시_검색하지_않고_그_뒤에_다시_시도한다() {
        Place place = domesticPlace("photo-domestic-13");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        List<PhotoView> first = service.photos(1L, place);

        now.set(now.get().plus(Duration.ofDays(31)));
        when(gemini.generateJson(anyString(), anyList(), anyString())).thenReturn(Optional.empty());
        assertThat(service.photos(1L, place)).isEqualTo(first);
        verify(kakaoImages, times(2)).search(anyString(), anyInt());

        now.set(now.get().plus(Duration.ofMinutes(59)));
        assertThat(service.photos(1L, place)).isEqualTo(first);
        verify(kakaoImages, times(2)).search(anyString(), anyInt());

        now.set(now.get().plus(Duration.ofMinutes(2)));
        geminiPicks("{\"picks\":[3,2]}");
        assertThat(service.photos(1L, place)).extracting(PhotoView::url)
                .containsExactly("https://img.example.com/photo3.jpg", "https://img.example.com/photo2.jpg");
        verify(kakaoImages, times(3)).search(anyString(), anyInt());
    }

    @Test
    void 갱신_때_이미지_받기가_일시_실패하면_기존_사진을_지우지_않는다() {
        Place place = domesticPlace("photo-domestic-14");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        List<PhotoView> first = service.photos(1L, place);

        now.set(now.get().plus(Duration.ofDays(31)));
        when(imageFetcher.fetch(anyString())).thenReturn(ImageFetcher.Result.failed());

        assertThat(service.photos(1L, place)).isEqualTo(first);
        assertThat(photoRepository.findByPlaceIdOrderByPositionAsc(place.getId())).hasSize(2);
        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.FOUND);
    }

    @Test
    void 이미지_받기가_일시_실패해_후보가_모자라면_결과_없음이_아니라_일시_실패로_저장한다() {
        Place place = domesticPlace("photo-domestic-15");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(3));
        when(imageFetcher.fetch(anyString())).thenReturn(ImageFetcher.Result.failed());

        assertThat(service().photos(1L, place)).isEmpty();
        assertThat(searchRepository.findById(place.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.RETRY);
    }

    @Test
    void 국내는_새_검색일_때만_사용자_사진_한도를_쓰고_넘으면_검색하지_않는다() {
        Place first = domesticPlace("photo-domestic-16");
        Place second = domesticPlace("photo-domestic-17");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1, 1_000, Duration.ofSeconds(30));

        assertThat(service.photos(5L, first)).hasSize(2);
        // 저장된 결과를 다시 보는 건 한도를 쓰지 않는다.
        assertThat(service.photos(5L, first)).hasSize(2);
        // 새 장소 검색은 한도를 넘어 숨기고, 장소 상태는 남기지 않는다(다른 사용자는 검색할 수 있게).
        assertThat(service.photos(5L, second)).isEmpty();
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        assertThat(searchRepository.findById(second.getId())).isEmpty();

        assertThat(service.photos(6L, second)).hasSize(2);
    }

    @Test
    void 사진용_Gemini_하루_몫을_넘으면_새_검색을_숨긴다() {
        Place first = domesticPlace("photo-domestic-18");
        Place second = domesticPlace("photo-domestic-19");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1_000, 1, Duration.ofSeconds(30));

        assertThat(service.photos(1L, first)).hasSize(2);
        assertThat(service.photos(1L, second)).isEmpty();

        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        assertThat(searchRepository.findById(second.getId()).orElseThrow().getStatus())
                .isEqualTo(PlacePhotoSearch.Status.RETRY);
    }

    @Test
    void 같은_장소를_동시에_요청하면_검색은_한_번이고_결과를_같이_쓴다() throws Exception {
        Place place = domesticPlace("photo-domestic-20");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<PhotoView>> leader = pool.submit(() -> service.photos(1L, place));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> followerThread = new AtomicReference<>();
            Future<List<PhotoView>> follower = pool.submit(() -> {
                followerThread.set(Thread.currentThread());
                return service.photos(2L, place);
            });
            awaitWaiting(followerThread);
            release.countDown();

            assertThat(leader.get(10, TimeUnit.SECONDS)).hasSize(2);
            assertThat(follower.get(10, TimeUnit.SECONDS)).isEqualTo(leader.get());
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void 먼저_시작한_검색이_오래_걸리면_기다리던_요청은_마감_뒤_503이고_검색은_끝까지_돌아_저장된다() throws Exception {
        Place place = domesticPlace("photo-domestic-21");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1_000, 1_000, Duration.ofMillis(200));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<PhotoView>> leader = pool.submit(() -> service.photos(1L, place));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            // 빈 배열이면 앱이 사진 칸을 숨기고 다시 묻지 않는다 — 503 + Retry-After로 다시 묻게 한다(#603).
            assertThatThrownBy(() -> service.photos(2L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS))
                    .as("먼저 시작한 요청도 검색 끝까지 묶이지 않는다")
                    .hasCauseInstanceOf(HeavyWorkRejectedException.class);

            release.countDown();
            // 요청 쪽의 마감이 검색 결과를 망가뜨리지 않는다 — 끝까지 돌아 저장된다.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (searchRepository.findById(place.getId()).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(service.photos(3L, place)).hasSize(2);
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void 같은_장소_10개가_동시에_와도_새_검색은_한_번이고_모든_요청이_마감_안에_503으로_끝난다() throws Exception {
        // #603 재현: 복제 몰림 측정(photo_cold-10)에서 10개 모두 앱 10초 시간 초과, 503 0건이었다.
        // 새 검색이 마감(여기서 500ms)보다 오래 걸려도(0.125 CPU) 어느 요청도 검색 끝까지 묶이지 않아야 한다.
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // 자리 없음 거절은 Retry-After 10, 기다리다 마감한 거절은 3(검색이 곧 끝나므로 짧게, 검수 M1).
        limiter = new HeavyWorkLimiter("photo", 2, Duration.ofMillis(20), 10, 3, registry);
        Place place = domesticPlace("photo-domestic-burst");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(20, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1_000, 1_000, Duration.ofMillis(500));
        int users = 10;
        ExecutorService pool = Executors.newFixedThreadPool(users);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < users; i++) {
                long userId = i + 1;
                results.add(pool.submit(() -> {
                    go.await();
                    long start = System.nanoTime();
                    Object outcome;
                    try {
                        outcome = service.photos(userId, place);
                    } catch (HeavyWorkRejectedException rejected) {
                        outcome = rejected;
                    }
                    return new Object[]{outcome, Duration.ofNanos(System.nanoTime() - start)};
                }));
            }
            go.countDown();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            for (Future<Object> result : results) {
                Object[] pair = (Object[]) result.get(3, TimeUnit.SECONDS);
                assertThat((Duration) pair[1]).as("요청은 마감 + 여유 안에 끝난다").isLessThan(Duration.ofSeconds(2));
                assertThat(pair[0]).as("검색이 끝나지 않았으니 빈 사진이 아니라 503(앱이 Retry-After 뒤 다시 묻는다)")
                        .isInstanceOf(HeavyWorkRejectedException.class);
                assertThat(((HeavyWorkRejectedException) pair[0]).retryAfterSeconds())
                        .as("검색은 계속 도니 짧게 뒤에 다시 묻게 한다").isEqualTo(3);
            }
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
            assertThat(registry.get("trova.heavy.rejected").tag("reason", "wait_timeout").counter().count())
                    .as("마감 503도 지표에 남는다(검수 M2)").isEqualTo(users);
            assertThat(registry.get("trova.heavy.rejected").tag("reason", "busy").counter().count()).isZero();

            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (searchRepository.findById(place.getId()).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(service.photos(1L, place)).as("검색은 뒤에서 끝나 저장되고, 다시 물으면 그 결과").hasSize(2);
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void 먼저_시작한_요청이_마감으로_503을_받아도_진행_중인_검색은_그대로라_뒤에_기다린_요청은_결과를_받는다() throws Exception {
        Place place = domesticPlace("photo-domestic-22");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1_000, 1_000, Duration.ofSeconds(1));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            AtomicReference<Thread> laterThread = new AtomicReference<>();
            Future<List<PhotoView>> later = pool.submit(() -> {
                laterThread.set(Thread.currentThread());
                return service.photos(2L, place);
            });
            awaitWaiting(laterThread);
            release.countDown();

            assertThat(later.get(5, TimeUnit.SECONDS)).as("마감에 걸린 요청이 진행 중 검색을 실패로 바꾸지 않는다").hasSize(2);
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // ---- 동시 처리 상한(#593) ----

    @Test
    void 새_검색이_동시_상한을_넘으면_한도를_쓰지_않고_바로_거절한다() throws Exception {
        limiter = limiter(1);
        Place busy = domesticPlace("photo-domestic-30");
        Place other = domesticPlace("photo-domestic-31");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        // 사용자 2의 사진 하루 한도는 1 — 거절이 한도를 썼다면 풀린 뒤의 다시 시도가 빈 배열이 된다.
        PlacePhotoService service = service(1_000_000, 900, 1, 1_000, Duration.ofSeconds(30));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<PhotoView>> leader = pool.submit(() -> service.photos(1L, busy));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            assertThatThrownBy(() -> service.photos(2L, other))
                    .isInstanceOf(HeavyWorkRejectedException.class)
                    .extracting(e -> ((HeavyWorkRejectedException) e).retryAfterSeconds()).isEqualTo(10);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
            assertThat(searchRepository.findById(other.getId())).as("거절은 결과를 저장하지 않는다").isEmpty();

            release.countDown();
            assertThat(leader.get(10, TimeUnit.SECONDS)).hasSize(2);
            assertThat(service.photos(2L, other)).as("자리가 나면 다시 시도가 된다(한도를 쓰지 않았다)").hasSize(2);
            verify(kakaoImages, times(2)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void 저장된_사진은_동시_상한에_닿아도_바로_준다() {
        Place place = domesticPlace("photo-domestic-32");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        limiter = limiter(1);
        PlacePhotoService service = service();
        List<PhotoView> first = service.photos(1L, place);

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThat(service.photos(2L, place)).isEqualTo(first).hasSize(2);
        } finally {
            held.close();
        }
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
    }

    @Test
    void 붐빌_때는_갱신할_때가_지난_사진이라도_전에_고른_것을_준다() {
        Place place = domesticPlace("photo-domestic-33");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        limiter = limiter(1);
        PlacePhotoService service = service();
        List<PhotoView> first = service.photos(1L, place);
        now.set(now.get().plus(Duration.ofDays(31)));

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThat(service.photos(2L, place)).isEqualTo(first).hasSize(2);
        } finally {
            held.close();
        }
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        // 상태를 바꾸지 않아 자리가 나면 다음 조회 때 갱신한다.
        service.photos(2L, place);
        verify(kakaoImages, times(2)).search(anyString(), anyInt());
    }

    @Test
    void 새_검색이_예외로_끝나도_자리를_돌려줘_다음_새_검색이_된다() {
        limiter = limiter(1);
        Place first = domesticPlace("photo-domestic-34");
        Place second = domesticPlace("photo-domestic-35");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        // 이미지 받기 예외는 선택기가 잡지 않는다 — 자리를 잡은 구간 밖으로 예외가 나간다.
        when(imageFetcher.fetch(anyString())).thenThrow(new IllegalStateException("fetch 실패"));
        PlacePhotoService service = service();

        assertThat(service.photos(1L, first)).isEmpty();

        doReturn(ImageFetcher.Result.ok(JPEG)).when(imageFetcher).fetch(anyString());
        assertThat(service.photos(1L, second)).as("상한 1에서 자리가 반납돼야 다음 새 검색이 된다").hasSize(2);
        assertThat(backfillTasks).isEmpty();
    }

    @Test
    void 새_검색이_예외로_끝나면_일시_실패를_저장해_다시_물어도_한도를_또_쓰지_않는다() {
        // 검수 L3: 503을 받은 앱이 Retry-After 뒤 다시 물을 때 저장된 것이 없으면 새 검색으로 사용자 한도를 또 쓴다.
        Place place = domesticPlace("photo-domestic-37");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        when(imageFetcher.fetch(anyString())).thenThrow(new IllegalStateException("fetch 실패"));
        // 사용자 1의 하루 한도 1 — 다시 물을 때 새 검색으로 들어가면 한도가 모자라 빈 배열이고 검색도 안 하지만,
        // 저장된 일시 실패가 있으면 아예 새 검색 단계에 가지 않는다(카카오 1회).
        PlacePhotoService service = service(1_000_000, 900, 1, 1_000, Duration.ofSeconds(30));

        assertThat(service.photos(1L, place)).isEmpty();
        assertThat(searchRepository.findById(place.getId())).get()
                .extracting(PlacePhotoSearch::getStatus).isEqualTo(PlacePhotoSearch.Status.RETRY);

        doReturn(ImageFetcher.Result.ok(JPEG)).when(imageFetcher).fetch(anyString());
        assertThat(service.photos(1L, place)).as("60분 동안은 저장된 일시 실패").isEmpty();
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        now.set(now.get().plus(Duration.ofMinutes(61)));
        assertThat(service.photos(2L, place)).as("그 뒤에는 다시 검색한다").hasSize(2);
    }

    @Test
    void 새_검색_중_Error가_나도_자리를_돌려주고_요청은_빈_배열로_끝난다() {
        limiter = limiter(1);
        Place first = domesticPlace("photo-domestic-38");
        Place second = domesticPlace("photo-domestic-39");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        when(imageFetcher.fetch(anyString())).thenThrow(new OutOfMemoryError("테스트용"));
        PlacePhotoService service = service();

        assertThat(service.photos(1L, first)).isEmpty();

        doReturn(ImageFetcher.Result.ok(JPEG)).when(imageFetcher).fetch(anyString());
        assertThat(service.photos(1L, second)).as("Error여도 자리는 돌아온다").hasSize(2);
    }

    @Test
    void 실행기가_닫혀_있으면_자리를_돌려주고_503을_준다() {
        limiter = limiter(1);
        Place place = domesticPlace("photo-domestic-40");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();
        searchExecutor.shutdown();

        assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);

        HeavyWorkLimiter.Permit permit = limiter.tryAcquire();
        assertThat(permit).as("거절 전에 자리를 돌려줬다").isNotNull();
        permit.close();
        verify(kakaoImages, never()).search(anyString(), anyInt());
        assertThat(searchRepository.findById(place.getId())).as("검색하지 않았으니 저장도 없다").isEmpty();
    }

    @Test
    void 실행기_스레드의_검색도_요청의_추적_정보를_로그에_남긴다() {
        Place place = domesticPlace("photo-domestic-41");
        AtomicReference<String> seen = new AtomicReference<>();
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            seen.set(MDC.get("traceId"));
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();

        MDC.put("traceId", "trace-603");
        try {
            assertThat(service.photos(1L, place)).hasSize(2);
        } finally {
            MDC.remove("traceId");
        }
        assertThat(seen.get()).isEqualTo("trace-603");
    }

    @Test
    void 먼저_시작한_요청이_거절되면_같은_장소를_기다리던_요청도_같이_거절받는다() throws Exception {
        Place place = domesticPlace("photo-domestic-36");
        CountDownLatch acquiring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // 먼저 시작한 요청이 자리를 기다리는 동안 다른 요청이 같은 장소를 기다리게 만든다.
        limiter = new HeavyWorkLimiter("photo", 1, Duration.ofSeconds(5), 10, new SimpleMeterRegistry()) {
            @Override
            public Permit tryAcquire() {
                acquiring.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }
        };
        PlacePhotoService service = service();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<PhotoView>> leader = pool.submit(() -> service.photos(1L, place));
            assertThat(acquiring.await(10, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> followerThread = new AtomicReference<>();
            Future<List<PhotoView>> follower = pool.submit(() -> {
                followerThread.set(Thread.currentThread());
                return service.photos(2L, place);
            });
            awaitWaiting(followerThread);
            release.countDown();

            assertThatThrownBy(() -> leader.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(HeavyWorkRejectedException.class);
            assertThatThrownBy(() -> follower.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(HeavyWorkRejectedException.class);
            assertThat(backfillTasks).as("대기열에는 한 번만").hasSize(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // ---- 거절한 새 검색을 뒤에서 해 두기(#593, 사용자 결정 2026-12-03) ----

    @Test
    void 거절하면_그_장소의_새_검색을_대기열에_넣고_다음_조회_때_결과를_준다() {
        limiter = limiter(1);
        Place place = domesticPlace("photo-domestic-40");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
        } finally {
            held.close();
        }
        assertThat(backfillTasks).hasSize(1);
        assertThat(backfill.pending()).isEqualTo(1);
        verify(kakaoImages, never()).search(anyString(), anyInt());

        runBackfill();

        assertThat(backfill.pending()).isZero();
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        assertThat(service.photos(1L, place)).as("다음 조회는 저장된 결과").hasSize(2);
        verify(kakaoImages, times(1)).search(anyString(), anyInt());
    }

    @Test
    void 같은_장소를_여러_번_거절해도_대기열에는_한_번만_넣는다() {
        limiter = limiter(1);
        Place place = domesticPlace("photo-domestic-41");
        PlacePhotoService service = service();

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            }
        } finally {
            held.close();
        }
        assertThat(backfillTasks).hasSize(1);
        assertThat(backfill.pending()).isEqualTo(1);
    }

    @Test
    void 대기열이_가득_차면_더_넣지_않고_거절만_한다() {
        limiter = limiter(1);
        backfill = backfill(2);
        Place a = domesticPlace("photo-domestic-42");
        Place b = domesticPlace("photo-domestic-43");
        Place c = domesticPlace("photo-domestic-44");
        PlacePhotoService service = service();

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            for (Place place : List.of(a, b, c)) {
                assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            }
        } finally {
            held.close();
        }
        assertThat(backfillTasks).as("상한 2를 넘는 세 번째는 버린다").hasSize(2);
        assertThat(backfill.pending()).isEqualTo(2);
    }

    @Test
    void 대기열_처리도_동시_상한을_지켜_자리가_없으면_검색하지_않는다() {
        limiter = limiter(1);
        backfillWait = Duration.ofMillis(50);
        Place place = domesticPlace("photo-domestic-45");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            runBackfill();
        } finally {
            held.close();
        }
        verify(kakaoImages, never()).search(anyString(), anyInt());
        assertThat(backfill.pending()).as("못 한 작업은 비워 다음 거절 때 다시 넣을 수 있다").isZero();
        assertThat(searchRepository.findById(place.getId())).isEmpty();
    }

    @Test
    void 대기열_검색도_사용자_사진_하루_한도를_지킨다() {
        limiter = limiter(1);
        Place used = domesticPlace("photo-domestic-46");
        Place place = domesticPlace("photo-domestic-47");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1, 1_000, Duration.ofSeconds(30));
        assertThat(service.photos(9L, used)).hasSize(2);

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThatThrownBy(() -> service.photos(9L, place)).isInstanceOf(HeavyWorkRejectedException.class);
        } finally {
            held.close();
        }
        runBackfill();

        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        assertThat(searchRepository.findById(place.getId())).isEmpty();
    }

    @Test
    void 대기열_작업_전에_다른_요청이_찾아_두었으면_다시_검색하지_않는다() {
        limiter = limiter(1);
        Place place = domesticPlace("photo-domestic-48");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service();

        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
        } finally {
            held.close();
        }
        assertThat(service.photos(1L, place)).hasSize(2);
        runBackfill();

        verify(kakaoImages, times(1)).search(anyString(), anyInt());
    }

    @Test
    void 거절한_요청은_진행_중_표시를_지운_뒤에_대기열에_넣어_뒤_작업이_건너뛰지_않는다() {
        Place place = domesticPlace("photo-domestic-49");
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(kakaoResults(4));
        geminiPicks("{\"picks\":[0,1]}");
        // 요청은 늘 거절되고(자리 없음), 뒤 작업은 자리를 받는다. 대기열은 넣자마자 같은 스레드에서 돈다 —
        // 거절한 요청이 자기 진행 중 표시를 지우기 전에 뒤 작업이 돌면, 그 표시를 남의 검색으로 보고 그냥 끝난다(재검수 N3).
        limiter = new HeavyWorkLimiter("photo", 1, Duration.ofMillis(20), 10, new SimpleMeterRegistry()) {
            @Override
            public Permit tryAcquire() {
                return null;
            }
        };
        backfill = new PhotoBackfillQueue(4, Runnable::run, new SimpleMeterRegistry());
        PlacePhotoService service = service();

        assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);

        verify(kakaoImages, times(1)).search(anyString(), anyInt());
        assertThat(searchRepository.findById(place.getId())).as("뒤 작업이 찾아 저장했다").isPresent();
    }

    @Test
    void 뒤_작업이_찾는_중인_장소를_요청하면_기다리지_않고_바로_거절한다() throws Exception {
        limiter = limiter(1);
        Place place = domesticPlace("photo-domestic-50");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return kakaoResults(4);
        });
        geminiPicks("{\"picks\":[0,1]}");
        PlacePhotoService service = service(1_000_000, 900, 1_000, 1_000, Duration.ofSeconds(30));
        HeavyWorkLimiter.Permit held = limiter.tryAcquire();
        try {
            assertThatThrownBy(() -> service.photos(1L, place)).isInstanceOf(HeavyWorkRejectedException.class);
        } finally {
            held.close();
        }
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> background = pool.submit(this::runBackfill);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            // 요청 스레드(Tomcat)를 뒤 작업 끝날 때까지(최대 30초) 붙잡지 않는다 — 503 + Retry-After(재검수 N7, ADR 0066 2항).
            long start = System.nanoTime();
            assertThatThrownBy(() -> service.photos(2L, place)).isInstanceOf(HeavyWorkRejectedException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));

            release.countDown();
            background.get(10, TimeUnit.SECONDS);
            assertThat(service.photos(2L, place)).as("뒤 작업이 끝난 뒤 다시 물으면 저장된 결과").hasSize(2);
            verify(kakaoImages, times(1)).search(anyString(), anyInt());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void awaitWaiting(AtomicReference<Thread> thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Thread t = thread.get();
            if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("기다리는 요청이 대기 상태가 되지 않음");
    }

    // ---- 해외 ----

    private void googleHasPhotos(String googleId) {
        when(google.listPhotos(googleId)).thenReturn(List.of(
                new GooglePhotoRef("places/" + googleId + "/photos/a1", 4032, 3024,
                        List.of(new Author("Kim", "https://maps.google.com/maps/contrib/1"))),
                new GooglePhotoRef("places/" + googleId + "/photos/b2", 800, 600, List.of(new Author("Lee", null))),
                new GooglePhotoRef("places/" + googleId + "/photos/c3", 800, 600, List.of())));
        when(google.photoUri(anyString(), anyInt())).thenAnswer(call ->
                "https://lh3.googleusercontent.com/" + ((String) call.getArgument(0)).replace('/', '_'));
    }

    @Test
    void 해외_장소는_구글_사진_2장과_찍은_사람_이름을_준다() {
        Place place = overseasPlace("photo-overseas-1");
        googleHasPhotos("photo-overseas-1");

        List<PhotoView> photos = service().photos(7L, place);

        assertThat(photos).hasSize(2);
        assertThat(photos.get(0).source()).isEqualTo("GOOGLE");
        assertThat(photos.get(0).url()).startsWith("https://lh3.googleusercontent.com/");
        assertThat(photos.get(0).attribution().name()).isEqualTo("Kim");
        assertThat(photos.get(0).attribution().uri()).isEqualTo("https://maps.google.com/maps/contrib/1");
        assertThat(photos.get(0).width()).isEqualTo(1200);
        assertThat(photos.get(0).height()).isEqualTo(900);
        assertThat(photos.get(1).attribution().name()).isEqualTo("Lee");
        verify(google, times(2)).photoUri(anyString(), anyInt());
        verify(dailyQuota).consumePlaceCall(7L);
        verify(kakaoImages, never()).search(anyString(), anyInt());
        // 구글 사진은 서버에 저장하지 않는다.
        assertThat(photoRepository.findByPlaceIdOrderByPositionAsc(place.getId())).isEmpty();
    }

    @Test
    void 월_상한에_닿으면_구글_사진_파일을_요청하지_않고_빈_배열() {
        // 900 자체는 GooglePhotoMonthlyCapTest가 본다. 여기서는 상한 4로 서비스가 멈추는지만 본다.
        Place place = overseasPlace("photo-overseas-2");
        googleHasPhotos("photo-overseas-2");
        PlacePhotoService service = service(1_000_000, 4);

        assertThat(service.photos(1L, place)).hasSize(2);
        assertThat(service.photos(1L, place)).hasSize(2);
        assertThat(service.photos(1L, place)).isEmpty();

        verify(google, times(4)).photoUri(anyString(), anyInt());
    }

    @Test
    void 사진이_1장뿐인_해외_장소는_파일_요청_없이_빈_배열() {
        Place place = overseasPlace("photo-overseas-3");
        when(google.listPhotos("photo-overseas-3")).thenReturn(List.of(
                new GooglePhotoRef("places/photo-overseas-3/photos/a1", 800, 600, List.of())));

        assertThat(service().photos(1L, place)).isEmpty();
        verify(google, never()).photoUri(anyString(), anyInt());
    }

    @Test
    void 구글_호출이_실패하면_빈_배열() {
        Place place = overseasPlace("photo-overseas-4");
        when(google.listPhotos(anyString())).thenThrow(new IllegalStateException("google 500"));

        assertThat(service().photos(1L, place)).isEmpty();
    }

    @Test
    void 사용자_장소_호출_한도를_넘으면_구글을_부르지_않고_빈_배열() {
        Place place = overseasPlace("photo-overseas-5");
        googleHasPhotos("photo-overseas-5");
        doThrow(new DailyQuotaService.QuotaExceededException("한도"))
                .when(dailyQuota).consumePlaceCall(anyLong());

        assertThat(service().photos(1L, place)).isEmpty();
        verify(google, never()).photoUri(anyString(), anyInt());
    }

    @Test
    void 구글_월_상한에_이미_닿았으면_사용자_한도를_깎지_않는다() {
        Place place = overseasPlace("photo-overseas-6");
        googleHasPhotos("photo-overseas-6");
        PlacePhotoService service = service(1_000_000, 2);

        assertThat(service.photos(3L, place)).hasSize(2);
        assertThat(service.photos(3L, place)).isEmpty();

        verify(dailyQuota, times(1)).consumePlaceCall(3L);
        assertThat(usageRepository.findAll()).filteredOn(u -> u.getUsageKey().startsWith("photo-u:"))
                .singleElement().extracting(u -> u.getUsed()).isEqualTo(1);
    }

    @Test
    void 사용자_사진_하루_한도를_넘으면_구글과_장소_호출_한도를_쓰지_않는다() {
        Place place = overseasPlace("photo-overseas-7");
        googleHasPhotos("photo-overseas-7");
        PlacePhotoService service = service(1_000_000, 900, 2, 1_000, Duration.ofSeconds(30));

        assertThat(service.photos(4L, place)).hasSize(2);
        assertThat(service.photos(4L, place)).hasSize(2);
        assertThat(service.photos(4L, place)).isEmpty();

        verify(dailyQuota, times(2)).consumePlaceCall(4L);
        verify(google, times(4)).photoUri(anyString(), anyInt());
        // 다른 사용자는 영향 없음
        assertThat(service.photos(5L, place)).hasSize(2);
    }

    @Test
    void 형식이_다른_구글_사진_이름은_버리고_요청하지_않는다() {
        Place place = overseasPlace("photo-overseas-8");
        when(google.listPhotos("photo-overseas-8")).thenReturn(List.of(
                new GooglePhotoRef("places/photo-overseas-8/photos/../../v1/evil", 800, 600, List.of()),
                new GooglePhotoRef("https://evil.example.com/photos/a", 800, 600, List.of()),
                new GooglePhotoRef("places/photo-overseas-8/photos/ok1", 800, 600, List.of()),
                new GooglePhotoRef("places/photo-overseas-8/photos/ok2?key=x", 800, 600, List.of()),
                new GooglePhotoRef("places/photo-overseas-8/photos/ok3", 800, 600, List.of())));
        when(google.photoUri(anyString(), anyInt())).thenReturn("https://lh3.googleusercontent.com/x");

        assertThat(service().photos(1L, place)).hasSize(2);

        verify(google).photoUri("places/photo-overseas-8/photos/ok1", PlacePhotoService.GOOGLE_MAX_WIDTH_PX);
        verify(google).photoUri("places/photo-overseas-8/photos/ok3", PlacePhotoService.GOOGLE_MAX_WIDTH_PX);
        verify(google, times(2)).photoUri(anyString(), anyInt());
    }

    @Test
    void 사진_파일_요청이_일부_실패해_2장이_안_되면_빈_배열() {
        Place place = overseasPlace("photo-overseas-9");
        googleHasPhotos("photo-overseas-9");
        when(google.photoUri("places/photo-overseas-9/photos/a1", PlacePhotoService.GOOGLE_MAX_WIDTH_PX))
                .thenThrow(new IllegalStateException("google 500"));

        assertThat(service().photos(1L, place)).isEmpty();

        doReturn("http://not-https.example.com/x")
                .when(google).photoUri("places/photo-overseas-9/photos/a1", PlacePhotoService.GOOGLE_MAX_WIDTH_PX);
        assertThat(service().photos(1L, place)).isEmpty();
    }

    private static byte[] jpeg() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB), "jpg", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

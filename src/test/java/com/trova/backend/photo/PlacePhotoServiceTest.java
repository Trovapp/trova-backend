package com.trova.backend.photo;

import com.trova.backend.admin.AiDashboardService;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlacePhotoSearch;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.photo.GooglePlacePhotoClient.Author;
import com.trova.backend.photo.GooglePlacePhotoClient.GooglePhotoRef;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.planner.GeminiJsonClient;
import com.trova.backend.repository.PhotoApiUsageRepository;
import com.trova.backend.repository.PlacePhotoRepository;
import com.trova.backend.repository.PlacePhotoSearchRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.service.ApiCallLogService;
import com.trova.backend.service.DailyQuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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

    @BeforeEach
    void setUp() {
        usageRepository.deleteAll();
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        when(imageFetcher.fetch(anyString())).thenReturn(Optional.of(JPEG));
    }

    @AfterEach
    void tearDown() {
        for (Long id : createdPlaces) {
            photoRepository.findByPlaceIdOrderByPositionAsc(id).forEach(photoRepository::delete);
            searchRepository.deleteById(id);
            placeRepository.deleteById(id);
        }
        usageRepository.deleteAll();
    }

    private PlacePhotoService service(long geminiDailyLimit, int googleCap) {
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
        GooglePhotoMonthlyCap cap = new GooglePhotoMonthlyCap(usageRepository, googleCap, clock);
        return new PlacePhotoService(store, selector, google, cap, dailyQuota, aiDashboardService, apiCallLogService,
                geminiDailyLimit, Duration.ofDays(30), Duration.ofDays(3), Duration.ofMinutes(60), clock);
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
        when(imageFetcher.fetch("https://img.example.com/photo0.jpg")).thenReturn(Optional.empty());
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

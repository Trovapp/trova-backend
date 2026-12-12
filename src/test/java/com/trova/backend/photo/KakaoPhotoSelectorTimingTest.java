package com.trova.backend.photo;

import com.trova.backend.entity.Place;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.photo.PhotoSearchTimings.Stage;
import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T83 원인 분석: 사진 새 검색이 어느 단계에서 시간을 쓰는지 나눠 적는다. 복제 측정에서 이미지 받기는 관문을 거치지 않아
 * (카카오·Gemini만 관문 기록이 있다) 받기·줄이기·Gemini 시간을 앱이 직접 적어야 한다.
 */
class KakaoPhotoSelectorTimingTest {

    private static final long MS = 1_000_000L;
    private static final byte[] JPEG = jpeg();

    private final AtomicLong clock = new AtomicLong();
    private final KakaoLocalApiClient kakaoLocal = mock(KakaoLocalApiClient.class);
    private final KakaoImageSearchClient kakaoImages = mock(KakaoImageSearchClient.class);
    private final ImageFetcher imageFetcher = mock(ImageFetcher.class);
    private final GeminiPhotoPicker picker = mock(GeminiPhotoPicker.class);
    // 가짜 시계를 받기 안에서 돌리므로 검색 스레드에서 한 장씩 받게 한다(겹쳐 받기는 KakaoPhotoSelectorFetchTest).
    private final KakaoPhotoSelector selector = new KakaoPhotoSelector(kakaoLocal, kakaoImages, imageFetcher, picker,
            mock(ApiCallLogService.class), Runnable::run, 1);

    @Test
    void 이름_보정_이미지_검색_받기_줄이기_Gemini_시간을_단계별로_적는다() {
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt())).thenAnswer(invocation -> {
            clock.addAndGet(90 * MS);
            return new KakaoKeywordSearchResponse(List.of());
        });
        when(kakaoImages.search(anyString(), anyInt())).thenAnswer(invocation -> {
            clock.addAndGet(80 * MS);
            return images(3);
        });
        when(imageFetcher.fetch(anyString())).thenAnswer(invocation -> {
            clock.addAndGet(1_500 * MS);
            return ImageFetcher.Result.ok(JPEG);
        });
        when(picker.pick(any(GeminiPhotoPicker.PlaceInfo.class), anyList())).thenAnswer(invocation -> {
            clock.addAndGet(3_000 * MS);
            return Optional.of(new GeminiPhotoPicker.Picks(List.of(0, 1), Map.of()));
        });
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);

        KakaoPhotoSelector.Selection selection = selector.select(place(), timings);

        assertThat(selection.outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FOUND);
        assertThat(timings.millis(Stage.NAME)).isEqualTo(90);
        assertThat(timings.millis(Stage.IMAGE_SEARCH)).isEqualTo(80);
        assertThat(timings.millis(Stage.FETCH)).isEqualTo(4_500);
        assertThat(timings.count(Stage.FETCH)).isEqualTo(3);
        assertThat(timings.count(Stage.DOWNSCALE)).isEqualTo(3);
        assertThat(timings.millis(Stage.GEMINI)).isEqualTo(3_000);
        assertThat(timings.count(Stage.GEMINI)).isEqualTo(1);
    }

    @Test
    void 받기에_실패한_장도_받기_시간과_횟수에_넣는다() {
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(images(2));
        when(imageFetcher.fetch(anyString())).thenAnswer(invocation -> {
            clock.addAndGet(5_000 * MS);
            return ImageFetcher.Result.failed();
        });
        PhotoSearchTimings timings = new PhotoSearchTimings(clock::get);

        KakaoPhotoSelector.Selection selection = selector.select(place(), timings);

        assertThat(selection.outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FAILED);
        assertThat(timings.millis(Stage.FETCH)).isEqualTo(10_000);
        assertThat(timings.count(Stage.FETCH)).isEqualTo(2);
        assertThat(timings.count(Stage.GEMINI)).isZero();
    }

    private static Place place() {
        return new Place("t83-timing", "연남토마 연남점", "restaurant", 4.5, 10, null, 37.5627, 126.9236,
                "대한민국 서울특별시 마포구 동교로46길 25");
    }

    private static List<KakaoImage> images(int count) {
        List<KakaoImage> images = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            images.add(new KakaoImage("blog", "https://img.example.com/t" + i + ".jpg",
                    "https://img.example.com/" + i + ".jpg", 1200, 900, "블로그", "https://blog.example.com/" + i));
        }
        return images;
    }

    private static byte[] jpeg() {
        try {
            BufferedImage image = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "jpg", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

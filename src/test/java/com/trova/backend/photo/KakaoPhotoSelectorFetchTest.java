package com.trova.backend.photo;

import com.trova.backend.entity.Place;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T86: 이미지 받기를 몇 장씩 미리(동시에) 해도, 쓰는 순서와 판단은 차례로 받을 때와 같아야 한다.
 * ABBA 2차에서 받기가 가장 큰 단계였다(검색 1건 받기 2.3~26.5초, 8~12장을 차례로).
 */
class KakaoPhotoSelectorFetchTest {

    private final KakaoLocalApiClient kakaoLocal = mock(KakaoLocalApiClient.class);
    private final KakaoImageSearchClient kakaoImages = mock(KakaoImageSearchClient.class);
    private final GeminiPhotoPicker picker = mock(GeminiPhotoPicker.class);

    @Test
    void 느린_이미지_여러_장을_기다리는_시간이_겹친다() {
        searchReturns(8);
        geminiPicks(List.of(0, 1, 2));
        FakeFetcher fetcher = new FakeFetcher(url -> new Answer(300, ok(url)));
        KakaoPhotoSelector selector = production(fetcher);

        long start = System.nanoTime();
        KakaoPhotoSelector.Selection selection = selector.select(place());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(selection.outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FOUND);
        assertThat(elapsedMs).as("8장 × 300ms를 차례로 받으면 2.4초").isLessThan(1_300);
    }

    @Test
    void 미리_받아도_후보_순서와_Gemini에_보내는_사진과_고른_결과가_차례로_받을_때와_같다() {
        searchReturns(16);
        geminiPicks(List.of(2, 0, 5));
        // 뒤 이미지일수록 빨리 끝나 순서가 뒤섞여 도착한다. 거절·일시 실패·못 읽는 원본(썸네일로 대신)을 섞는다.
        Function<String, Answer> plan = url -> {
            int index = index(url);
            int delay = (16 - index) * 15;
            if (url.contains("/t")) {
                return new Answer(5, ok(url));
            }
            if (index == 1 || index == 9) {
                return new Answer(delay, ImageFetcher.Result.rejected());
            }
            if (index == 3 || index == 6) {
                return new Answer(delay, ImageFetcher.Result.failed());
            }
            if (index == 4) {
                return new Answer(delay, ImageFetcher.Result.ok(new byte[]{1, 2, 3}));
            }
            return new Answer(delay, ok(url));
        };

        Run sequential = run(sequential(new FakeFetcher(plan)));
        Run parallel = run(production(new FakeFetcher(plan)));

        assertThat(parallel.selection().outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FOUND);
        // 후보 = 0,2,4(썸네일),5,7,8,10,11번(앞 12장 시도) → Gemini 2·0·5번 = 4·0·8번 이미지.
        assertThat(parallel.selection().picked()).extracting(KakaoImage::imageUrl).containsExactly(
                "https://img.example.com/4.jpg", "https://img.example.com/0.jpg", "https://img.example.com/8.jpg");
        Map<String, String> reasons = new HashMap<>();
        parallel.selection().trace().forEach(judged -> reasons.put(judged.image().imageUrl(), judged.reason()));
        assertThat(reasons.get("https://img.example.com/1.jpg")).startsWith("앱에서 안 뜸");
        assertThat(reasons.get("https://img.example.com/3.jpg")).startsWith("받기 일시 실패");
        assertThat(reasons.get("https://img.example.com/12.jpg")).isEqualTo("후보 수 상한으로 보지 않음");
        assertThat(parallel.selection().picked()).isEqualTo(sequential.selection().picked());
        assertThat(parallel.selection().trace()).isEqualTo(sequential.selection().trace());
        assertThat(parallel.selection().note()).isEqualTo(sequential.selection().note());
        assertThat(parallel.geminiInput()).isEqualTo(sequential.geminiInput());
    }

    @Test
    void 받기_일시_실패로_후보가_모자라면_차례로_받을_때처럼_일시_실패로_끝난다() {
        searchReturns(14);
        Function<String, Answer> plan = url -> index(url) == 0
                ? new Answer(10, ok(url)) : new Answer(10, ImageFetcher.Result.failed());

        Run sequential = run(sequential(new FakeFetcher(plan)));
        FakeFetcher parallelFetcher = new FakeFetcher(plan);
        Run parallel = run(production(parallelFetcher));

        assertThat(parallel.selection().outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FAILED);
        assertThat(parallel.selection().note()).isEqualTo(sequential.selection().note());
        assertThat(parallel.selection().trace()).isEqualTo(sequential.selection().trace());
        assertThat(parallelFetcher.started.get()).as("받는 장 수 상한은 그대로").isEqualTo(KakaoPhotoSelector.MAX_FETCH_TRIES);
    }

    @Test
    void 동시에_받는_장_수와_전체_받는_장_수에_상한이_있다() {
        searchReturns(20);
        geminiPicks(List.of(0, 1));
        FakeFetcher fetcher = new FakeFetcher(url -> new Answer(40, ok(url)));

        production(fetcher).select(place());

        assertThat(fetcher.maxActive.get()).isLessThanOrEqualTo(KakaoPhotoSelector.FETCH_AHEAD);
        assertThat(fetcher.maxActive.get()).as("실제로 겹쳐 받는다").isGreaterThan(1);
        assertThat(fetcher.started.get()).isLessThanOrEqualTo(KakaoPhotoSelector.MAX_FETCH_TRIES);
    }

    @Test
    void 후보가_다_차면_미리_받던_이미지를_기다리지_않고_끊는다() {
        searchReturns(20);
        geminiPicks(List.of(0, 1));
        // 앞 8장은 바로, 그 뒤는 10초 — 후보 8장이 차면 뒤 받기는 필요 없다.
        FakeFetcher fetcher = new FakeFetcher(url -> new Answer(index(url) < 8 ? 5 : 10_000, ok(url)));

        long start = System.nanoTime();
        KakaoPhotoSelector.Selection selection = production(fetcher).select(place());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(selection.outcome()).isEqualTo(KakaoPhotoSelector.Outcome.FOUND);
        assertThat(elapsedMs).isLessThan(3_000);
        assertThat(fetcher.started.get()).as("8장 뒤를 미리 받고 있었다").isGreaterThan(8);
        assertThat(fetcher.awaitInterrupted(fetcher.started.get() - 8)).as("남은 받기는 끊긴다").isTrue();
    }

    @Test
    void 받기에서_난_예외는_그대로_밖으로_나간다() {
        searchReturns(4);
        ImageFetcher fetcher = url -> {
            throw new IllegalStateException("fetch 실패");
        };

        assertThatThrownBy(() -> production(fetcher).select(place()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("fetch 실패");
    }

    private record Answer(long delayMs, ImageFetcher.Result result) {
    }

    private record Run(KakaoPhotoSelector.Selection selection, List<String> geminiInput) {
    }

    private Run run(KakaoPhotoSelector selector) {
        KakaoPhotoSelector.Selection selection = selector.select(place());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<byte[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(picker, atLeast(0)).pick(any(), captor.capture());
        List<String> input = new ArrayList<>();
        if (!captor.getAllValues().isEmpty()) {
            for (byte[] bytes : captor.getValue()) {
                input.add(HexFormat.of().formatHex(bytes));
            }
        }
        clearInvocations(picker);
        return new Run(selection, input);
    }

    private KakaoPhotoSelector production(ImageFetcher fetcher) {
        return new KakaoPhotoSelector(kakaoLocal, kakaoImages, fetcher, picker, mock(ApiCallLogService.class));
    }

    private KakaoPhotoSelector sequential(ImageFetcher fetcher) {
        return new KakaoPhotoSelector(kakaoLocal, kakaoImages, fetcher, picker, mock(ApiCallLogService.class),
                Runnable::run, 1);
    }

    private void searchReturns(int count) {
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        List<KakaoImage> images = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            images.add(new KakaoImage("blog", "https://img.example.com/t" + i + ".jpg",
                    "https://img.example.com/" + i + ".jpg", 1200, 900, "블로그", "https://blog.example.com/" + i));
        }
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(images);
    }

    private void geminiPicks(List<Integer> picks) {
        when(picker.pick(any(GeminiPhotoPicker.PlaceInfo.class), anyList()))
                .thenReturn(Optional.of(new GeminiPhotoPicker.Picks(picks, Map.of(1, "다른 가게"))));
    }

    private static int index(String url) {
        String name = url.substring(url.lastIndexOf('/') + 1).replace("t", "").replace(".jpg", "");
        return Integer.parseInt(name);
    }

    private static final Map<Integer, byte[]> JPEGS = new ConcurrentHashMap<>();

    /** 장마다 다른 JPEG — Gemini에 보낸 축소본의 순서까지 비교할 수 있게. */
    private static ImageFetcher.Result ok(String url) {
        int index = index(url) + (url.contains("/t") ? 100 : 0);
        return ImageFetcher.Result.ok(JPEGS.computeIfAbsent(index, KakaoPhotoSelectorFetchTest::jpeg));
    }

    private static byte[] jpeg(int seed) {
        try {
            BufferedImage image = new BufferedImage(64 + seed, 48, BufferedImage.TYPE_INT_RGB);
            image.setRGB(seed % 64, 0, 0xFFFFFF);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "jpg", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Place place() {
        return new Place("t86-fetch", "연남토마 연남점", "restaurant", 4.5, 10, null, 37.5627, 126.9236,
                "대한민국 서울특별시 마포구 동교로46길 25");
    }

    /** 주소별로 정해진 시간만큼 (끊길 수 있게) 기다렸다가 정해진 결과를 준다. 동시에 받는 수를 센다. */
    private static final class FakeFetcher implements ImageFetcher {

        private final Function<String, Answer> plan;
        private final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        final AtomicInteger started = new AtomicInteger();
        private final List<String> interrupted = Collections.synchronizedList(new ArrayList<>());

        FakeFetcher(Function<String, Answer> plan) {
            this.plan = plan;
        }

        @Override
        public Result fetch(String url) {
            if (!url.contains("/t")) {
                started.incrementAndGet();
            }
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                Answer answer = plan.apply(url);
                Thread.sleep(answer.delayMs());
                return answer.result();
            } catch (InterruptedException e) {
                interrupted.add(url);
                Thread.currentThread().interrupt();
                return Result.failed();
            } finally {
                active.decrementAndGet();
            }
        }

        boolean awaitInterrupted(int expected) {
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < deadline) {
                if (interrupted.size() >= expected) {
                    return true;
                }
                Thread.onSpinWait();
            }
            return interrupted.size() >= expected;
        }
    }
}

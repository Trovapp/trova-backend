package com.trova.backend.photo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.trova.backend.entity.Place;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClient;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.photo.PhotoSearchTimings.Stage;
import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * T86 로컬 측정(외부 호출 없음) — 기본 테스트에서는 건너뛴다. TROVA_PHOTO_FETCH_BENCH=1일 때만 돈다.
 * 가짜 이미지 서버(localhost, 지연·크기·실패가 섞인 분포)를 두고 실제 ImageFetcherImpl·ImageDownscaler로 선택기를 돌려
 * 차례로 받기(before: 검색 스레드에서 한 장씩) vs 앞서 받기(after: FETCH_AHEAD장)의 받기·줄이기 시간과 힙 최고치를 비교한다.
 * 카카오 검색·Gemini는 가짜(즉시 응답)다. 결과는 build/photo-fetch-bench/result.md.
 *
 * 분포(장소마다 kept 16장, 시드 고정이라 before·after가 같은 서버 동작을 본다):
 * 정상 75%(첫 바이트까지 150~1500ms, 크기 1200×900 60% · 2000×1500 30% · 4000×3000 10%), 느린 정상 7%(2.5~4초),
 * 404 8%·403 HTML(핫링크 차단) 5%(100ms), 시간 초과 5%(6초 → 마감 5초에 일시 실패).
 * 앞서 받는 장 수는 KakaoPhotoSelector.FETCH_AHEAD(운영 기본값)를 쓴다 — 다른 값을 재려면 그 상수를 잠시 바꿔 돌린다.
 */
@EnabledIfEnvironmentVariable(named = "TROVA_PHOTO_FETCH_BENCH", matches = "1")
class PhotoFetchLocalBench {

    private static final int PLACES = 6;
    private static final int IMAGES_PER_PLACE = 16;
    private static final int ROUNDS = 2;

    private static final String FAKE_HOST = "https://img.bench.test";

    private final Map<String, Plan> plans = new HashMap<>();
    private String base;
    private final Map<String, byte[]> jpegs = new HashMap<>();

    private record Plan(int status, long delayMs, String size) {
    }

    private record Measure(long fetchMs, long downscaleMs, long totalMs, long heapPeakKiB, int fetches) {
    }

    @Test
    void 차례로_받기와_앞서_받기의_받기_줄이기_시간과_힙_최고치를_비교한다() throws Exception {
        jpegs.put("m", noiseJpeg(1200, 900));
        jpegs.put("l", noiseJpeg(2000, 1500));
        jpegs.put("xl", noiseJpeg(4000, 3000));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::serve);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            List<List<KakaoImage>> places = new ArrayList<>();
            for (int p = 0; p < PLACES; p++) {
                places.add(place(p));
            }
            // 데우기(JIT·연결) — 기록하지 않는다.
            run(places.subList(0, 1), Runnable::run, 1, false);
            run(places.subList(0, 1), null, KakaoPhotoSelector.FETCH_AHEAD, false);

            List<String> rows = new ArrayList<>();
            List<Measure> before = new ArrayList<>();
            List<Measure> after = new ArrayList<>();
            for (int round = 0; round < ROUNDS + 1; round++) {
                // ABBA 순서로 번갈아 잰다. 마지막 회차는 힙만 잰다(GC를 계속 불러 시간은 쓰지 않는다).
                boolean memoryPass = round == ROUNDS;
                boolean beforeFirst = round % 2 == 0;
                for (int k = 0; k < 2; k++) {
                    boolean sequential = (k == 0) == beforeFirst;
                    Measure m = sequential ? run(places, Runnable::run, 1, memoryPass)
                            : run(places, null, KakaoPhotoSelector.FETCH_AHEAD, memoryPass);
                    String mode = sequential ? "before(차례로)" : "after(앞서 " + KakaoPhotoSelector.FETCH_AHEAD + "장)";
                    if (memoryPass) {
                        rows.add("| 힙 | " + mode + " | - | - | - | " + String.format("%.1f", m.heapPeakKiB() / 1024.0) + " | " + m.fetches() + " |");
                    } else {
                        (sequential ? before : after).add(m);
                        rows.add("| " + (round + 1) + " | " + mode + " | " + m.fetchMs() + " | " + m.downscaleMs() + " | "
                                + m.totalMs() + " | - | " + m.fetches() + " |");
                    }
                }
            }
            long beforeFetch = before.stream().mapToLong(Measure::fetchMs).sum();
            long afterFetch = after.stream().mapToLong(Measure::fetchMs).sum();
            StringBuilder out = new StringBuilder();
            out.append("장소 ").append(PLACES).append("곳 × kept ").append(IMAGES_PER_PLACE).append("장, 회차당 합(ms). 원본 크기: ")
                    .append("1200×900 ").append(jpegs.get("m").length / 1024).append("KiB · 2000×1500 ")
                    .append(jpegs.get("l").length / 1024).append("KiB · 4000×3000 ")
                    .append(jpegs.get("xl").length / 1024).append("KiB. 최대 힙 ")
                    .append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append("MiB\n\n");
            out.append("| 회차 | 방식 | 받기 | 줄이기 | 선택 합계 | 살아 있는 힙 최고(GC 뒤, 기준 대비 MiB) | 받기 횟수 |\n"
                    + "|---|---|---|---|---|---|---|\n");
            rows.forEach(r -> out.append(r).append('\n'));
            out.append("\n받기 합 before ").append(beforeFetch).append(" → after ").append(afterFetch)
                    .append(String.format(" (%.0f%%)%n", 100.0 * (afterFetch - beforeFetch) / beforeFetch));
            Path dir = Path.of("build", "photo-fetch-bench");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("result.md"), out.toString(), StandardCharsets.UTF_8);
            System.out.println(out);
            assertThat(afterFetch).isLessThan(beforeFetch);
        } finally {
            server.stop(0);
        }
    }

    /**
     * memoryPass면 옆 스레드가 5ms마다 GC를 부르고 힙 사용량을 본다 — GC 뒤 사용량 = 그 순간 살아 있는 객체(받아 둔 원본·디코딩
     * 배열 포함)라, 힙 상한(운영 144MiB)에 실제로 들어가야 하는 양의 최고치가 된다. GC 때문에 시간은 의미가 없다.
     */
    private Measure run(List<List<KakaoImage>> places, Executor executor, int ahead, boolean memoryPass)
            throws InterruptedException {
        ImageFetcherImpl real = new ImageFetcherImpl(ImageFetcherImpl.TOTAL_TIMEOUT, false, uri -> true);
        ImageFetcher fetcher = url -> real.fetch(url.replace(FAKE_HOST, base));
        long fetch = 0;
        long downscale = 0;
        int fetches = 0;
        System.gc();
        Thread.sleep(200);
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        long baseline = memory.getHeapMemoryUsage().getUsed();
        AtomicLong peak = new AtomicLong(baseline);
        AtomicBoolean sampling = new AtomicBoolean(memoryPass);
        Thread sampler = Thread.ofPlatform().daemon().start(() -> {
            while (sampling.get()) {
                System.gc();
                peak.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(), Math::max);
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        long start = System.nanoTime();
        for (List<KakaoImage> images : places) {
            KakaoPhotoSelector selector = selector(fetcher, images, executor, ahead);
            PhotoSearchTimings timings = new PhotoSearchTimings();
            KakaoPhotoSelector.Selection selection = selector.select(benchPlace(), timings);
            assertThat(selection.outcome()).isNotNull();
            fetch += timings.millis(Stage.FETCH);
            downscale += timings.millis(Stage.DOWNSCALE);
            fetches += timings.count(Stage.FETCH);
        }
        long total = (System.nanoTime() - start) / 1_000_000;
        sampling.set(false);
        sampler.join();
        return new Measure(fetch, downscale, total, (peak.get() - baseline) / 1024, fetches);
    }

    private KakaoPhotoSelector selector(ImageFetcher fetcher, List<KakaoImage> images, Executor executor, int ahead) {
        KakaoLocalApiClient kakaoLocal = mock(KakaoLocalApiClient.class);
        when(kakaoLocal.searchKeywordNear(anyString(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));
        KakaoImageSearchClient kakaoImages = mock(KakaoImageSearchClient.class);
        when(kakaoImages.search(anyString(), anyInt())).thenReturn(images);
        GeminiPhotoPicker picker = mock(GeminiPhotoPicker.class);
        when(picker.pick(any(GeminiPhotoPicker.PlaceInfo.class), anyList()))
                .thenReturn(Optional.of(new GeminiPhotoPicker.Picks(List.of(0, 1, 2), Map.of())));
        if (executor == null) {
            return new KakaoPhotoSelector(kakaoLocal, kakaoImages, fetcher, picker, mock(ApiCallLogService.class));
        }
        return new KakaoPhotoSelector(kakaoLocal, kakaoImages, fetcher, picker, mock(ApiCallLogService.class),
                executor, ahead);
    }

    private List<KakaoImage> place(int p) {
        Random random = new Random(86_000L + p);
        List<KakaoImage> images = new ArrayList<>();
        for (int i = 0; i < IMAGES_PER_PLACE; i++) {
            String path = "/p" + p + "/" + i + ".jpg";
            double roll = random.nextDouble();
            double sizeRoll = random.nextDouble();
            String size = sizeRoll < 0.6 ? "m" : sizeRoll < 0.9 ? "l" : "xl";
            Plan plan;
            if (roll < 0.75) {
                plan = new Plan(200, 150 + random.nextInt(1_350), size);
            } else if (roll < 0.82) {
                plan = new Plan(200, 2_500 + random.nextInt(1_500), size);
            } else if (roll < 0.90) {
                plan = new Plan(404, 100, size);
            } else if (roll < 0.95) {
                plan = new Plan(403, 100, size);
            } else {
                plan = new Plan(200, 6_000, size);
            }
            plans.put(path, plan);
            plans.put("/t" + path, new Plan(200, 50, "m"));
            // 후보 규칙은 https만 통과시킨다 — 가짜 주소로 두고 받을 때 로컬 서버로 바꾼다(run의 fetcher).
            images.add(new KakaoImage("blog", FAKE_HOST + "/t" + path, FAKE_HOST + path, 1200, 900, "블로그",
                    "https://blog.example.com/" + p + "/" + i));
        }
        return images;
    }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            Plan plan = plans.get(exchange.getRequestURI().getPath());
            if (plan == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            try {
                Thread.sleep(plan.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (plan.status() != 200) {
                byte[] html = "<html>blocked</html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html");
                exchange.sendResponseHeaders(plan.status(), html.length);
                exchange.getResponseBody().write(html);
                return;
            }
            byte[] body = jpegs.get(plan.size());
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, body.length);
            OutputStream out = exchange.getResponseBody();
            out.write(body);
        } catch (IOException e) {
            // 클라이언트가 마감으로 끊은 경우.
        }
    }

    /** 실제 사진처럼 압축이 덜 되는 JPEG(그라데이션 + 잡음). */
    private static byte[] noiseJpeg(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(width);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int r = (x * 255 / width + random.nextInt(40)) & 0xFF;
                int g = (y * 255 / height + random.nextInt(40)) & 0xFF;
                int b = random.nextInt(60) + 80;
                image.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    private static Place benchPlace() {
        return new Place("t86-bench", "연남토마 연남점", "restaurant", 4.5, 10, null, 37.5627, 126.9236,
                "대한민국 서울특별시 마포구 동교로46길 25");
    }
}

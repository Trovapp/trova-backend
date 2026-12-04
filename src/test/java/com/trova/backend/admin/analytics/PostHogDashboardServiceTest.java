package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsFakes.Call;
import com.trova.backend.admin.analytics.AnalyticsFakes.FakeHttp;
import com.trova.backend.admin.analytics.AnalyticsFakes.MutableClock;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogConfigResult;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogIncomplete;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogMissing;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.ApiError;
import com.trova.backend.admin.analytics.AnalyticsResponses.CheckFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.DashboardResponse;
import com.trova.backend.admin.analytics.AnalyticsResponses.EventSeen;
import com.trova.backend.admin.analytics.AnalyticsResponses.PostHogCheckOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.StatusResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_KEY;
import static com.trova.backend.admin.analytics.AnalyticsFakes.POSTHOG;
import static com.trova.backend.admin.analytics.AnalyticsFakes.connectFails;
import static com.trova.backend.admin.analytics.AnalyticsFakes.json;
import static com.trova.backend.admin.analytics.AnalyticsFakes.ok;
import static com.trova.backend.admin.analytics.AnalyticsFakes.posthog;
import static com.trova.backend.admin.analytics.AnalyticsFakes.sparseTables;
import static com.trova.backend.admin.analytics.AnalyticsFakes.status;
import static org.assertj.core.api.Assertions.assertThat;

class PostHogDashboardServiceTest {

    private static final PostHogConfigResult OK = new PostHogOk(POSTHOG);
    private static final Map<String, Function<Call, CompletableFuture<AnalyticsHttp.Result>>> NONE = Map.of();

    /** 실제 PostHog에서 받은 retention 400 본문과 같은 모양 */
    private static final String NO_COMMON_TYPE_DETAIL = "ClickHouse couldn't find a common type for these expressions.\n"
            + "Cast comparison operands, conditional branches, or UNION columns to the same type.";

    private final MutableClock clock = new MutableClock(AnalyticsFakes.DASH_NOW);
    private final List<String> logs = new CopyOnWriteArrayList<>();

    private PostHogDashboardService service(FakeHttp http, PostHogConfigResult config, Duration timeout) {
        return new PostHogDashboardService(() -> config, http, clock, timeout, PostHogDashboardService.CACHE_TTL, logs::add);
    }

    private PostHogDashboardService service(FakeHttp http) {
        return service(http, OK, Duration.ofSeconds(10));
    }

    private static FakeHttp fake(Map<String, Function<Call, CompletableFuture<AnalyticsHttp.Result>>> fail) {
        return new FakeHttp(posthog(sparseTables(), fail));
    }

    private static Function<Call, CompletableFuture<AnalyticsHttp.Result>> always(CompletableFuture<AnalyticsHttp.Result> r) {
        return c -> r;
    }

    @Test
    void 쿼리_API에_HogQL을_Bearer_키로_보낸다() {
        FakeHttp http = fake(NONE);
        service(http).getDashboard(30, false);
        Call first = http.calls.get(0);
        assertThat(first.url()).isEqualTo("https://eu.posthog.com/api/projects/12345/query/");
        assertThat(first.headers()).containsEntry("Authorization", "Bearer " + FAKE_KEY);
        Map<?, ?> body = AnalyticsFakes.JSON.readValue(first.body(), Map.class);
        assertThat(((Map<?, ?>) body.get("query")).get("kind")).isEqualTo("HogQLQuery");
    }

    @Test
    void 쿼리_6개를_부르고_60초_동안은_캐시_새로_받기는_30초가_지나야_다시_부른다() {
        FakeHttp http = fake(NONE);
        PostHogDashboardService svc = service(http);
        DashboardResponse a = svc.getDashboard(30, false);
        assertThat(a).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isFalse());
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(10));
        assertThat(svc.getDashboard(30, false)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isTrue());
        assertThat(http.calls).hasSize(6);
        // 새로 받기를 연달아 눌러도 마지막 조회 30초 안에는 PostHog를 부르지 않는다(시간당 한도 보호)
        assertThat(svc.getDashboard(30, true)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isTrue());
        clock.advance(Duration.ofSeconds(19));
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(1));
        assertThat(svc.getDashboard(30, true)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isFalse());
        assertThat(http.calls).hasSize(12);
        clock.advance(Duration.ofSeconds(59));
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(12);
        clock.advance(Duration.ofSeconds(1));
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(18);
    }

    @Test
    void 실패를_캐시한_뒤_만료되면_다시_조회해_성공으로_바뀌고_60초_캐시한다() {
        FakeHttp http = fake(NONE);
        http.set(always(status(500, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(svc.getDashboard(30, false)).isInstanceOf(DashboardFailed.class);
        assertThat(http.calls).hasSize(6);
        // 실패 30초 캐시 안에서는 (새로 받기가 아니면) 다시 부르지 않는다
        clock.advance(Duration.ofSeconds(29));
        assertThat(svc.getDashboard(30, false)).isInstanceOf(DashboardFailed.class);
        assertThat(http.calls).hasSize(6);
        http.set(posthog(sparseTables(), NONE));
        clock.advance(Duration.ofSeconds(1));
        assertThat(svc.getDashboard(30, false)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isFalse());
        assertThat(http.calls).hasSize(12);
        // 이제 성공 항목이라 60초 보관(실패 30초가 남아 있지 않다)
        clock.advance(Duration.ofSeconds(59));
        assertThat(svc.getDashboard(30, false)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isTrue());
        assertThat(http.calls).hasSize(12);
        clock.advance(Duration.ofSeconds(1));
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(18);
    }

    @Test
    void PostHog에는_동시에_3개까지만_보내고_나머지는_자리가_나면_보낸다() throws Exception {
        Map<String, String> tables = sparseTables();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            FakeHttp http = new FakeHttp(c -> {
                max.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                CompletableFuture<AnalyticsHttp.Result> f = new CompletableFuture<>();
                timer.schedule(() -> {
                    inFlight.decrementAndGet();
                    f.complete(new AnalyticsHttp.Result(200,
                            tables.getOrDefault(AnalyticsFakes.queryName(c), "{\"columns\":[],\"results\":[]}")));
                }, 30, TimeUnit.MILLISECONDS);
                return f;
            });
            PostHogDashboardService svc = service(http);
            // 기간 3개(6개씩)와 연결 상태(1개)가 겹쳐도 PostHog에 동시에 가는 쿼리는 3개뿐
            List<Future<?>> fs = List.of(
                    pool.submit(() -> svc.getDashboard(7, false)),
                    pool.submit(() -> svc.getDashboard(30, false)),
                    pool.submit(() -> svc.getDashboard(90, false)),
                    pool.submit(() -> svc.getStatus(false)));
            for (Future<?> f : fs) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertThat(fs.get(0).get()).isInstanceOf(DashboardOk.class);
            assertThat(fs.get(1).get()).isInstanceOf(DashboardOk.class);
            assertThat(fs.get(2).get()).isInstanceOf(DashboardOk.class);
            assertThat(((StatusResponse) fs.get(3).get()).check()).isInstanceOf(PostHogCheckOk.class);
            assertThat(http.calls).hasSize(19);
            assertThat(max.get()).isEqualTo(3);
        } finally {
            pool.shutdownNow();
            timer.shutdownNow();
        }
    }

    @Test
    void 자리를_기다린_시간은_쿼리_시간_제한에_들지_않는다() {
        // 쿼리 하나는 400ms(시간 제한 600ms 안), 6개를 3개씩 두 차례면 800ms라 기다림까지 세면 둘째 차례가 시간 초과
        Map<String, String> tables = sparseTables();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            FakeHttp http = new FakeHttp(c -> {
                CompletableFuture<AnalyticsHttp.Result> f = new CompletableFuture<>();
                timer.schedule(() -> f.complete(new AnalyticsHttp.Result(200,
                        tables.getOrDefault(AnalyticsFakes.queryName(c), "{\"columns\":[],\"results\":[]}"))),
                        400, TimeUnit.MILLISECONDS);
                return f;
            });
            DashboardResponse r = service(http, OK, Duration.ofMillis(600)).getDashboard(30, false);
            assertThat(r).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.data().failed()).isEmpty());
            assertThat(logs).isEmpty();
        } finally {
            timer.shutdownNow();
        }
    }

    @Test
    void 자리_대기_한도는_한_기간_묶음의_차례_수만큼_시간_제한() {
        assertThat(PostHogClient.waitLimit(Duration.ofSeconds(10), 3)).isEqualTo(Duration.ofSeconds(20));
        assertThat(PostHogClient.waitLimit(Duration.ofSeconds(10), 4)).isEqualTo(Duration.ofSeconds(20));
        assertThat(PostHogClient.waitLimit(Duration.ofSeconds(10), 6)).isEqualTo(Duration.ofSeconds(10));
        assertThat(PostHogClient.waitLimit(Duration.ofSeconds(10), 1)).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void 새로_받기_하한은_기간별로_따로다() {
        FakeHttp http = fake(NONE);
        PostHogDashboardService svc = service(http);
        svc.getDashboard(30, true);
        svc.getDashboard(7, true);
        svc.getDashboard(30, true);
        svc.getDashboard(7, true);
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void 인증_실패도_30초_캐시해_다시_부르지_않고_마지막_성공_값은_유지한다() {
        FakeHttp http = fake(NONE);
        PostHogDashboardService svc = service(http);
        svc.getDashboard(30, false);
        http.set(always(status(401, "{}")));
        clock.advance(Duration.ofSeconds(60));
        DashboardFailed first = (DashboardFailed) svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(12);
        clock.advance(Duration.ofSeconds(29));
        DashboardFailed again = (DashboardFailed) svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(12);
        assertThat(again).isEqualTo(first);
        assertThat(again.lastGood()).isNotNull();
        clock.advance(Duration.ofSeconds(1));
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(18);
    }

    @Test
    void 시간_초과도_캐시해_다음_요청은_기다리지_않는다() {
        FakeHttp never = new FakeHttp(c -> new CompletableFuture<>());
        PostHogDashboardService svc = service(never, OK, Duration.ofMillis(100));
        assertThat(((DashboardFailed) svc.getDashboard(7, false)).error()).isEqualTo(ApiError.of("network"));
        long started = System.nanoTime();
        assertThat(((DashboardFailed) svc.getDashboard(7, false)).error()).isEqualTo(ApiError.of("network"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(50));
        assertThat(never.calls).hasSize(6);
    }

    @Test
    void 키가_없으면_캐시하지_않아_키를_넣은_뒤_바로_보인다() {
        FakeHttp http = fake(NONE);
        PostHogConfigResult[] current = {new PostHogMissing()};
        PostHogDashboardService svc = new PostHogDashboardService(() -> current[0], http, clock, Duration.ofSeconds(10),
                PostHogDashboardService.CACHE_TTL, logs::add);
        assertThat(svc.getDashboard(7, false)).isInstanceOf(DashboardFailed.class);
        current[0] = OK;
        assertThat(svc.getDashboard(7, false)).isInstanceOf(DashboardOk.class);
    }

    @Test
    void 변환_중_예외는_500_대신_upstream과_마지막_성공_값() {
        Map<String, String> tables = sparseTables();
        FakeHttp http = new FakeHttp(posthog(tables, NONE));
        PostHogDashboardService svc = service(http);
        svc.getDashboard(30, false);
        Map<String, String> broken = sparseTables();
        broken.put("overview", AnalyticsFakes.table(AnalyticsFakes.row("real_events_90", 1, "today", "x")));
        http.set(posthog(broken, NONE));
        clock.advance(Duration.ofSeconds(60));
        DashboardFailed r = (DashboardFailed) svc.getDashboard(30, false);
        assertThat(r.error()).isEqualTo(ApiError.of("upstream"));
        assertThat(r.lastGood()).isNotNull();
        assertThat(logs).anySatisfy(l -> assertThat(l).startsWith("[admin-analytics] 변환 실패: "));
    }

    @Test
    void 응답_본문이_상한을_넘으면_upstream() {
        FakeHttp http = new FakeHttp(c -> CompletableFuture.failedFuture(new AnalyticsHttp.BodyTooLargeException()));
        DashboardFailed r = (DashboardFailed) service(http).getDashboard(7, false);
        assertThat(r.error()).isEqualTo(ApiError.of("upstream"));
        assertThat(logs).anySatisfy(l -> assertThat(l).contains("upstream · 응답이 너무 큼"));
    }

    @Test
    void 연결_실패_로그에는_원인_클래스_이름만_남는다() {
        FakeHttp http = new FakeHttp(c -> CompletableFuture.failedFuture(new IllegalArgumentException("bad header " + FAKE_KEY)));
        service(http).getDashboard(7, false);
        assertThat(logs).contains("[admin-analytics] 조회 실패 overview: network · IllegalArgumentException");
        assertThat(String.join("\n", logs)).doesNotContain(FAKE_KEY).doesNotContain("bad header");
    }

    @Test
    void 연결_상태도_동시_요청은_한_번만_조회한다() throws Exception {
        CompletableFuture<AnalyticsHttp.Result> gate = new CompletableFuture<>();
        String events = AnalyticsFakes.table(AnalyticsFakes.row("event", "trip_created", "cnt", 8, "last_seen", "2026-11-26 17:00:00"));
        FakeHttp http = new FakeHttp(c -> gate.thenApply(x -> new AnalyticsHttp.Result(200, events)));
        PostHogDashboardService svc = service(http);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<StatusResponse>> fs = List.of(
                    pool.submit(() -> svc.getStatus(true)),
                    pool.submit(() -> svc.getStatus(true)),
                    pool.submit(() -> svc.getStatus(true)));
            while (http.calls.isEmpty()) {
                Thread.onSpinWait();
            }
            Thread.sleep(200);
            gate.complete(null);
            for (Future<StatusResponse> f : fs) {
                assertThat(f.get(5, TimeUnit.SECONDS).check()).isInstanceOf(PostHogCheckOk.class);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(http.calls).hasSize(1);
    }

    @Test
    void 연결_상태_확인_실패는_30초_캐시하고_새로_받기면_바로_다시_부른다() {
        FakeHttp http = new FakeHttp(always(status(500, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(svc.getStatus(false).check()).isInstanceOf(CheckFailed.class);
        clock.advance(Duration.ofSeconds(29));
        svc.getStatus(false);
        assertThat(http.calls).hasSize(1);
        svc.getStatus(true);
        assertThat(http.calls).hasSize(2);
    }

    @Test
    void 실패_캐시는_새로_받기면_5초_뒤_다시_조회하고_성공_캐시는_30초_안이면_그대로_준다() {
        FakeHttp http = fake(NONE);
        http.set(always(status(500, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(svc.getDashboard(30, false)).isInstanceOf(DashboardFailed.class);
        assertThat(http.calls).hasSize(6);
        // 실패 중 새로 받기 연타는 5초 하한 안에서는 외부를 부르지 않는다(PostHog 한도 보호)
        http.set(posthog(sparseTables(), NONE));
        clock.advance(Duration.ofSeconds(4));
        assertThat(svc.getDashboard(30, true)).isInstanceOf(DashboardFailed.class);
        assertThat(http.calls).hasSize(6);
        // 재시작 직후 첫 조회가 실패해도 [다시 연결]·메뉴 재진입(refresh=1)이 30초를 기다리지 않는다
        clock.advance(Duration.ofSeconds(1));
        assertThat(svc.getDashboard(30, true)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isFalse());
        assertThat(http.calls).hasSize(12);
        // 성공 캐시는 새로 받기 하한 30초를 그대로 지킨다(PostHog 한도 보호)
        clock.advance(Duration.ofSeconds(29));
        assertThat(svc.getDashboard(30, true)).isInstanceOfSatisfying(DashboardOk.class, ok -> assertThat(ok.cached()).isTrue());
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void 한도_초과_429_실패는_새로_받기여도_30초_동안_다시_부르지_않는다() {
        FakeHttp http = new FakeHttp(always(status(429, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(((DashboardFailed) svc.getDashboard(30, false)).error()).isEqualTo(new ApiError("upstream", 429, null));
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(29));
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(1));
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void 일부_실패한_묶음도_새로_받기면_5초_뒤_다시_조회한다() {
        FakeHttp http = fake(Map.of("retention", c -> status(400, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(((DashboardOk) svc.getDashboard(30, false)).data().failed()).containsExactly("retention");
        http.set(posthog(sparseTables(), NONE));
        clock.advance(Duration.ofSeconds(5));
        assertThat(((DashboardOk) svc.getDashboard(30, true)).data().failed()).isEmpty();
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void retention만_429인_일부_실패는_새로_받기여도_30초_동안_다시_부르지_않는다() {
        FakeHttp http = fake(Map.of("retention", c -> status(429, "{}")));
        PostHogDashboardService svc = service(http);
        assertThat(((DashboardOk) svc.getDashboard(30, false)).data().failed()).containsExactly("retention");
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(29));
        assertThat(((DashboardOk) svc.getDashboard(30, true)).data().failed()).containsExactly("retention");
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(1));
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void 전부_실패에_500과_429가_섞이면_첫_오류가_500이어도_새로_받기를_30초_막는다() {
        FakeHttp http = new FakeHttp(c -> "overview".equals(AnalyticsFakes.queryName(c)) ? status(500, "{}") : status(429, "{}"));
        PostHogDashboardService svc = service(http);
        assertThat(((DashboardFailed) svc.getDashboard(30, false)).error()).isEqualTo(new ApiError("upstream", 500, null));
        clock.advance(Duration.ofSeconds(29));
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(6);
    }

    @Test
    void 키_오류_401_403은_새로_받기여도_30초_동안_다시_부르지_않는다() {
        for (int code : new int[] {401, 403}) {
            FakeHttp http = new FakeHttp(always(status(code, "{}")));
            PostHogDashboardService svc = service(http);
            svc.getDashboard(30, false);
            clock.advance(Duration.ofSeconds(29));
            svc.getDashboard(30, true);
            assertThat(svc.getStatus(false).check()).isInstanceOf(CheckFailed.class);
            clock.advance(Duration.ofSeconds(29));
            svc.getStatus(true);
            assertThat(http.calls).hasSize(7);
            clock.advance(Duration.ofSeconds(60));
        }
    }

    @Test
    void 새로_받기_여부는_묶음_오류에_429_401_403이_하나라도_있으면_막는다() {
        ApiError e500 = new ApiError("upstream", 500, null);
        assertThat(PostHogDashboardService.retryOnRefresh(List.of(e500, ApiError.of("network")))).isTrue();
        assertThat(PostHogDashboardService.retryOnRefresh(List.of(e500, new ApiError("upstream", 429, null)))).isFalse();
        assertThat(PostHogDashboardService.retryOnRefresh(List.of(new ApiError("unauthorized", 401, null)))).isFalse();
        assertThat(PostHogDashboardService.retryOnRefresh(List.of(new ApiError("unauthorized", 403, null)))).isFalse();
    }

    @Test
    void 실패_캐시_뒤_새로_받기_두_개가_동시에_와도_한_번만_조회한다() throws Exception {
        FakeHttp http = new FakeHttp(always(status(500, "{}")));
        PostHogDashboardService svc = service(http);
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(5));
        CompletableFuture<AnalyticsHttp.Result> gate = new CompletableFuture<>();
        Map<String, String> tables = sparseTables();
        http.set(c -> gate.thenApply(x -> new AnalyticsHttp.Result(200,
                tables.getOrDefault(AnalyticsFakes.queryName(c), "{\"columns\":[],\"results\":[]}"))));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<DashboardResponse>> fs = List.of(
                    pool.submit(() -> svc.getDashboard(30, true)),
                    pool.submit(() -> svc.getDashboard(30, true)));
            while (http.calls.size() < 9) {
                Thread.onSpinWait();
            }
            Thread.sleep(200);
            gate.complete(null);
            for (Future<DashboardResponse> f : fs) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isInstanceOf(DashboardOk.class);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(http.calls).hasSize(12);
        // 끝난 직후 들어온 새로 받기도 다시 부르지 않는다(성공 하한 30초)
        svc.getDashboard(30, true);
        assertThat(http.calls).hasSize(12);
    }

    @Test
    void 키가_없으면_missing이고_PostHog를_부르지_않는다() {
        FakeHttp http = fake(NONE);
        DashboardResponse r = service(http, new PostHogMissing(), Duration.ofSeconds(10)).getDashboard(7, false);
        assertThat(r).isEqualTo(new DashboardFailed(ApiError.of("missing"), null));
        assertThat(http.calls).isEmpty();
    }

    @Test
    void 값이_빠지면_incomplete와_빠진_이름() {
        PostHogConfigResult inc = new PostHogIncomplete(List.of(AnalyticsKeys.POSTHOG_KEY), null, "12345");
        DashboardResponse r = service(fake(NONE), inc, Duration.ofSeconds(10)).getDashboard(7, false);
        assertThat(((DashboardFailed) r).error()).isEqualTo(ApiError.incomplete(List.of("POSTHOG_QUERY_API_KEY")));
    }

    @Test
    void 인증_실패면_unauthorized이고_마지막_성공_값을_같이_준다() {
        FakeHttp http = fake(NONE);
        PostHogDashboardService svc = service(http);
        svc.getDashboard(30, false);
        http.set(always(status(401, "{}")));
        clock.advance(Duration.ofSeconds(60));
        DashboardFailed r = (DashboardFailed) svc.getDashboard(30, false);
        assertThat(r.error()).isEqualTo(new ApiError("unauthorized", 401, null));
        assertThat(r.lastGood()).isNotNull();
        assertThat(r.lastGood().data().totals().realEvents90()).isEqualTo(40);
        assertThat(r.lastGood().fetchedAt()).isEqualTo("2026-12-01T09:00:00.000Z");
    }

    @Test
    void 네트워크_오류는_network이고_오류에_키가_섞이지_않는다() {
        DashboardResponse r = service(new FakeHttp(c -> connectFails(FAKE_KEY))).getDashboard(7, false);
        assertThat(((DashboardFailed) r).error()).isEqualTo(ApiError.of("network"));
        assertThat(json(r)).doesNotContain(FAKE_KEY);
        assertThat(String.join("\n", logs)).doesNotContain(FAKE_KEY).contains("[admin-analytics] 조회 실패 overview: network");
    }

    @Test
    void 시간_제한을_넘기면_network로_답하고_기다리지_않는다() {
        FakeHttp never = new FakeHttp(c -> new CompletableFuture<>());
        long started = System.nanoTime();
        DashboardResponse r = service(never, OK, Duration.ofMillis(100)).getDashboard(7, false);
        assertThat(((DashboardFailed) r).error()).isEqualTo(ApiError.of("network"));
        // 쿼리 6개가 동시에 돌므로 시간 제한 한 번만큼만 기다린다
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void 모두_500이면_upstream() {
        DashboardResponse r = service(new FakeHttp(always(status(500, "{}")))).getDashboard(7, false);
        assertThat(((DashboardFailed) r).error()).isEqualTo(new ApiError("upstream", 500, null));
    }

    @Test
    void retention만_400이면_나머지는_정상이고_failed에_retention만_있다() {
        String body = json(Map.of("type", "validation_error", "code", "no_common_type", "detail", NO_COMMON_TYPE_DETAIL));
        FakeHttp http = fake(Map.of("retention", c -> status(400, body)));
        PostHogDashboardService svc = service(http);
        DashboardOk r = (DashboardOk) svc.getDashboard(30, false);
        assertThat(r.data().failed()).containsExactly("retention");
        assertThat(r.data().totals().realEvents90()).isEqualTo(40);
        assertThat(r.data().cohorts()).isEmpty();
        // 실패가 섞인 결과는 30초만 캐시하고 마지막 성공 값으로 남기지 않는다
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(6);
        clock.advance(Duration.ofSeconds(30));
        svc.getDashboard(30, false);
        assertThat(http.calls).hasSize(12);
        http.set(always(status(401, "{}")));
        clock.advance(Duration.ofSeconds(30));
        assertThat(((DashboardFailed) svc.getDashboard(30, false)).lastGood()).isNull();
    }

    @Test
    void 세션_쿼리_둘_중_하나만_실패해도_세션_묶음_전체를_실패로() {
        DashboardOk r = (DashboardOk) service(fake(Map.of("sessionsId", c -> status(500, "{}")))).getDashboard(7, false);
        assertThat(r.data().failed()).containsExactly("sessions");
    }

    @Test
    void 개요가_실패하면_데이터_거의_없음으로_단정하지_않는다() {
        DashboardOk r = (DashboardOk) service(fake(Map.of("overview", c -> status(500, "{}")))).getDashboard(7, false);
        assertThat(r.data().mode()).isEqualTo("normal");
        assertThat(r.data().failed()).containsExactly("overview");
    }

    @Test
    void 한_쿼리라도_인증_실패나_네트워크면_전체_연결_실패() {
        DashboardResponse a = service(fake(Map.of("funnel", c -> status(401, "{}")))).getDashboard(7, false);
        assertThat(((DashboardFailed) a).error()).isEqualTo(new ApiError("unauthorized", 401, null));
        DashboardResponse b = service(fake(Map.of("features", c -> connectFails(FAKE_KEY)))).getDashboard(7, false);
        assertThat(((DashboardFailed) b).error()).isEqualTo(ApiError.of("network"));
    }

    @Test
    void 실패한_조회_이름과_code_detail을_로그_한_줄로_남기고_키와_code는_응답에_없다() {
        String body = json(Map.of("type", "validation_error", "code", "no_common_type",
                "detail", NO_COMMON_TYPE_DETAIL + " " + FAKE_KEY));
        DashboardResponse r = service(fake(Map.of("retention", c -> status(400, body)))).getDashboard(30, false);
        assertThat(logs).containsExactly("[admin-analytics] 조회 실패 retention: upstream · 400 · no_common_type · "
                + "ClickHouse couldn't find a common type for these expressions. Cast comparison operands, conditional branches, "
                + "or UNION columns to the same type. [숨김]");
        assertThat(String.join("\n", logs)).doesNotContain(FAKE_KEY).doesNotContainPattern("\\b40\\b");
        assertThat(json(r)).doesNotContain("no_common_type").doesNotContain(FAKE_KEY);
    }

    @Test
    void 성공하면_로그가_없다() {
        service(fake(NONE)).getDashboard(7, false);
        assertThat(logs).isEmpty();
    }

    @Test
    void 같은_기간_동시_요청은_한_번만_조회한다() throws Exception {
        CompletableFuture<AnalyticsHttp.Result> gate = new CompletableFuture<>();
        Map<String, String> tables = sparseTables();
        FakeHttp http = new FakeHttp(c -> gate.thenApply(x -> new AnalyticsHttp.Result(200,
                tables.getOrDefault(AnalyticsFakes.queryName(c), "{\"columns\":[],\"results\":[]}"))));
        PostHogDashboardService svc = service(http);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<DashboardResponse>> fs = List.of(
                    pool.submit(() -> svc.getDashboard(30, false)),
                    pool.submit(() -> svc.getDashboard(30, false)),
                    pool.submit(() -> svc.getDashboard(30, false)));
            // 첫 요청이 동시 한도(3개)만큼 보낼 때까지 기다린 뒤 나머지가 합류할 시간을 준다
            while (http.calls.size() < 3) {
                Thread.onSpinWait();
            }
            Thread.sleep(200);
            gate.complete(null);
            for (Future<DashboardResponse> f : fs) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isInstanceOf(DashboardOk.class);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(http.calls).hasSize(6);
    }

    @Test
    void 연결_상태는_키_값_없이_호스트_프로젝트_실제_이벤트_목록() {
        String events = AnalyticsFakes.table(AnalyticsFakes.row("event", "trip_created", "cnt", 8, "last_seen", "2026-11-26 17:00:00"));
        StatusResponse s = service(new FakeHttp(c -> ok(events))).getStatus(false);
        assertThat(s.configured()).isTrue();
        assertThat(s.keyFileFound()).isTrue();
        assertThat(s.host()).isEqualTo("https://eu.posthog.com");
        assertThat(s.projectId()).isEqualTo("12345");
        assertThat(s.missing()).isEmpty();
        assertThat(s.check()).isEqualTo(new PostHogCheckOk("2026-12-01T09:00:00.000Z",
                List.of(new EventSeen("trip_created", 8, "2026-11-26 17:00:00"))));
        assertThat(s.expectedEvents()).anySatisfy(e -> {
            assertThat(e.name()).isEqualTo("같이 고치기");
            assertThat(e.event()).isNull();
        });
        assertThat(s.expectedEvents()).extracting(AnalyticsResponses.ExpectedEvent::event)
                .contains("video_analysis_succeeded", "app_backgrounded");
        assertThat(json(s)).doesNotContain(FAKE_KEY);
    }

    @Test
    void 연결_상태_키_없음이면_확인하지_않고_인증_실패는_check에() {
        StatusResponse missing = service(fake(NONE), new PostHogMissing(), Duration.ofSeconds(10)).getStatus(false);
        assertThat(missing.keyFileFound()).isFalse();
        assertThat(missing.configured()).isFalse();
        assertThat(missing.check()).isNull();
        StatusResponse bad = service(new FakeHttp(always(status(403, "{}")))).getStatus(false);
        assertThat(bad.check()).isEqualTo(new CheckFailed("2026-12-01T09:00:00.000Z", new ApiError("unauthorized", 403, null)));
    }
}

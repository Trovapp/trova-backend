package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsFakes.Call;
import com.trova.backend.admin.analytics.AnalyticsFakes.FakeHttp;
import com.trova.backend.admin.analytics.AnalyticsFakes.MutableClock;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaConfigResult;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaMissing;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.AiDay;
import com.trova.backend.admin.analytics.AnalyticsResponses.ApiError;
import com.trova.backend.admin.analytics.AnalyticsResponses.Db;
import com.trova.backend.admin.analytics.AnalyticsResponses.Errors;
import com.trova.backend.admin.analytics.AnalyticsResponses.GrafanaStatus;
import com.trova.backend.admin.analytics.AnalyticsResponses.Health;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAi;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiFailed;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiOk;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAiResponse;
import com.trova.backend.admin.analytics.AnalyticsResponses.TimePoint;
import com.trova.backend.admin.analytics.PromClient.Point;
import com.trova.backend.admin.analytics.PromClient.Series;
import com.trova.backend.admin.analytics.PromQueries.Planned;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_GRAFANA_TOKEN;
import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_PROM_URL;
import static com.trova.backend.admin.analytics.AnalyticsFakes.GRAFANA;
import static com.trova.backend.admin.analytics.AnalyticsFakes.NOW_SEC;
import static com.trova.backend.admin.analytics.AnalyticsFakes.PROM_FAKE_FAILURE;
import static com.trova.backend.admin.analytics.AnalyticsFakes.PROM_NOW;
import static com.trova.backend.admin.analytics.AnalyticsFakes.PROM_UNAUTHORIZED;
import static com.trova.backend.admin.analytics.AnalyticsFakes.json;
import static com.trova.backend.admin.analytics.AnalyticsFakes.l;
import static com.trova.backend.admin.analytics.AnalyticsFakes.matrix;
import static com.trova.backend.admin.analytics.AnalyticsFakes.normalProm;
import static com.trova.backend.admin.analytics.AnalyticsFakes.prom;
import static com.trova.backend.admin.analytics.AnalyticsFakes.s;
import static com.trova.backend.admin.analytics.AnalyticsFakes.status;
import static com.trova.backend.admin.analytics.AnalyticsFakes.vector;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** trova-admin server/serverAi.test.ts와 같은 입력 → 같은 출력. */
class ServerAiServiceTest {

    private static final GrafanaConfigResult OK = new GrafanaOk(GRAFANA);
    private static final Map<String, Function<Call, CompletableFuture<AnalyticsHttp.Result>>> NONE = Map.of();

    private final MutableClock clock = new MutableClock(PROM_NOW);
    private final List<String> logs = new CopyOnWriteArrayList<>();

    private ServerAiService service(FakeHttp http, GrafanaConfigResult config, Duration timeout) {
        return new ServerAiService(() -> config, http, clock, timeout, PostHogDashboardService.CACHE_TTL, logs::add);
    }

    private ServerAiService service(FakeHttp http) {
        return service(http, OK, Duration.ofSeconds(10));
    }

    private static List<Series> parse(String body) {
        return PromClient.parsePromBody(AnalyticsFakes.JSON.readValue(body, Object.class));
    }

    private static Map<String, List<Series>> parsedNormal() {
        Map<String, List<Series>> m = new HashMap<>();
        normalProm().forEach((k, v) -> m.put(k, parse(v)));
        return m;
    }

    /* ---------- PromQL ---------- */

    @Test
    void 지표_라벨_이름은_상수에서_헬스_체크_경로는_응답_시간_오류율에서_뺀다() {
        Map<String, Planned> plan = PromQueries.serverQueries(30, PROM_NOW);
        assertThat(plan.get("healthNow").query()).isEqualTo(new PromQueries.Instant("max(probe_success{job=\"trova-health\"})", NOW_SEC));
        assertThat(plan.get("p95Range").query().expr()).isEqualTo(
                "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{job=\"trova-prod\",uri!~\"/actuator.*\"}[5m])))");
        assertThat(plan.get("reqByStatus").query().expr()).isEqualTo(
                "sum by (status) (increase(http_server_requests_seconds_count{job=\"trova-prod\",uri!~\"/actuator.*\"}[24h]))");
        assertThat(plan.get("memPctRange").query().expr()).isEqualTo(
                "max(100 * sum by (instance) (jvm_memory_used_bytes{job=\"trova-prod\",area=\"heap\"}) / sum by (instance) "
                        + "(jvm_memory_max_bytes{job=\"trova-prod\",area=\"heap\"} > 0))");
        assertThat(plan.get("memPct").query().expr()).isEqualTo(plan.get("memPctRange").query().expr());
        assertThat(plan.get("aiTokens").query().expr())
                .isEqualTo("sum by (gen_ai_token_type) (increase(gen_ai_client_token_usage_total{job=\"trova-prod\"}[1h]))");
        assertThat(plan).hasSize(18);
    }

    @Test
    void 그래프는_5분_다운_확인은_1분_AI는_1시간_간격() {
        Map<String, Planned> plan = PromQueries.serverQueries(30, PROM_NOW);
        assertThat(plan.get("p95Range").query()).isEqualTo(new PromQueries.Range(plan.get("p95Range").query().expr(),
                NOW_SEC - 86400, NOW_SEC, 300));
        assertThat(((PromQueries.Range) plan.get("healthRange").query()).step()).isEqualTo(60);
        PromQueries.Range ai = (PromQueries.Range) plan.get("aiCalls").query();
        assertThat(ai.step()).isEqualTo(3600);
        assertThat(ai.end()).isEqualTo(NOW_SEC);
    }

    @Test
    void 기간은_보존_기간_14일_안으로_줄인다() {
        assertThat(PromQueries.aiWindow(7, NOW_SEC).availableDays()).isEqualTo(7);
        assertThat(PromQueries.aiWindow(30, NOW_SEC).availableDays()).isEqualTo(14);
        assertThat(PromQueries.aiWindow(90, NOW_SEC).availableDays()).isEqualTo(14);
        PromQueries.AiWindow w = PromQueries.aiWindow(90, NOW_SEC);
        assertThat(w.start()).isEqualTo(PromQueries.kstDayStart(NOW_SEC) - 13 * 86400);
        assertThat(PromQueries.serverQueries(90, PROM_NOW).get("aiAvg").query().expr()).contains("[" + w.seconds() + "s]");
        assertThat(NOW_SEC - w.start()).isLessThanOrEqualTo(14 * 86400);
    }

    @Test
    void 주소는_query_query_range에_PromQL을_인코딩해_붙인다() {
        assertThat(PromClient.promUrl(GRAFANA, new PromQueries.Instant("sum(x{a=\"b\"})", 10)))
                .isEqualTo(FAKE_PROM_URL + "/api/v1/query?query=sum%28x%7Ba%3D%22b%22%7D%29&time=10");
        assertThat(PromClient.promUrl(GRAFANA, new PromQueries.Range("up", 1, 2, 60)))
                .isEqualTo(FAKE_PROM_URL + "/api/v1/query_range?query=up&start=1&end=2&step=60");
    }

    /* ---------- 변환 ---------- */

    @Test
    void vector_matrix_scalar를_같은_모양으로_NaN_Inf는_null() {
        assertThat(parse(vector(s(Map.of("a", "1"), "NaN"))))
                .containsExactly(new Series(Map.of("a", "1"), List.of(new Point(NOW_SEC, null))));
        assertThat(parse(matrix(l(Map.of(), List.of(new Object[]{1, "2"}, new Object[]{2, "+Inf"})))).get(0).points())
                .containsExactly(new Point(1, 2.0), new Point(2, null));
        assertThat(parse("{\"status\":\"success\",\"data\":{\"resultType\":\"scalar\",\"result\":[5,\"3\"]}}").get(0).points())
                .containsExactly(new Point(5, 3.0));
        assertThatThrownBy(() -> parse("{\"status\":\"error\",\"error\":\"x\"}")).isInstanceOf(GrafanaException.class);
    }

    @Test
    void 빈_결과는_null_데이터_없음() {
        ServerAi d = ServerTransform.buildServerAi(Map.of(), 30, PROM_NOW, List.of());
        assertThat(d.health()).isEqualTo(new Health(null, null, null, null, null));
        assertThat(d.latency().p95Ms()).isNull();
        assertThat(d.latency().series()).isEmpty();
        assertThat(d.errors()).isEqualTo(new Errors(null, null, null, false));
        assertThat(d.memory().pct()).isNull();
        assertThat(d.ai().calls()).isNull();
        assertThat(d.ai().tokens()).isNull();
        assertThat(d.ai().daily()).hasSize(30).allSatisfy(x -> assertThat(x.calls()).isNull());
    }

    @Test
    void scalar는_마지막_숫자_값_그래프는_NaN_점을_건너뛰고_한국_시각으로() {
        assertThat(ServerTransform.scalar(parse(matrix(l(Map.of(), List.of(new Object[]{1, "3"}, new Object[]{2, "NaN"}))))))
                .isEqualTo(3.0);
        List<TimePoint> pts = ServerTransform.toPoints(parse(matrix(l(Map.of(),
                List.of(new Object[]{NOW_SEC, "0.2"}, new Object[]{NOW_SEC + 300, "NaN"})))), 1000, 0);
        assertThat(pts).containsExactly(new TimePoint("12:00", 200));
        assertThat(ServerTransform.kstClock(NOW_SEC)).isEqualTo("12:00");
        assertThat(ServerTransform.kstDate(NOW_SEC)).isEqualTo("12/2");
    }

    private static List<Series> minutes(Object... vals) {
        List<Object[]> pts = new ArrayList<>();
        for (int i = 0; i < vals.length; i++) {
            pts.add(new Object[]{i * 60, vals[i]});
        }
        return parse(matrix(l(Map.of(), pts)));
    }

    @Test
    void 다운_횟수는_1에서_0으로_바뀐_횟수와_실패한_분() {
        assertThat(ServerTransform.countDowns(minutes(1, 1, 0, 0, 1, 0, 1))).isEqualTo(new ServerTransform.Downs(2, 3));
        assertThat(ServerTransform.countDowns(minutes(0, 1))).isEqualTo(new ServerTransform.Downs(1, 1));
        assertThat(ServerTransform.countDowns(minutes("NaN"))).isNull();
        assertThat(ServerTransform.countDowns(List.of())).isNull();
    }

    @Test
    void 오류율은_5xx_비율이고_status_라벨이_없으면_합계만() {
        assertThat(ServerTransform.errorStats(parse(vector(s(Map.of("status", "200"), 990), s(Map.of("status", "500"), 6),
                s(Map.of("status", "502"), 4))))).isEqualTo(new Errors(1000L, 10L, 1.0, true));
        assertThat(ServerTransform.errorStats(parse(vector(s(Map.of(), 500))))).isEqualTo(new Errors(500L, null, null, false));
    }

    @Test
    void 토큰은_입력_출력_라벨이_있으면_나누고_total은_빼며_라벨이_없으면_합계() {
        long t = PromQueries.kstDayStart(NOW_SEC) + 7200;
        ServerTransform.AiDaily split = ServerTransform.aiDaily(7, NOW_SEC, null, parse(matrix(
                l(Map.of("gen_ai_token_type", "input"), List.<Object[]>of(new Object[]{t, 100})),
                l(Map.of("gen_ai_token_type", "output"), List.<Object[]>of(new Object[]{t, 20})),
                l(Map.of("gen_ai_token_type", "total"), List.<Object[]>of(new Object[]{t, 120})))));
        AiDay last = split.daily().get(split.daily().size() - 1);
        assertThat(last.tokens()).isEqualTo(120);
        assertThat(last.inputTokens()).isEqualTo(100);
        assertThat(last.outputTokens()).isEqualTo(20);
        assertThat(last.calls()).isNull();
        assertThat(split.tokenSplit()).isTrue();
        ServerTransform.AiDaily noLabel = ServerTransform.aiDaily(7, NOW_SEC, null,
                parse(matrix(l(Map.of(), List.<Object[]>of(new Object[]{t, 50})))));
        AiDay nl = noLabel.daily().get(noLabel.daily().size() - 1);
        assertThat(nl.tokens()).isEqualTo(50);
        assertThat(nl.inputTokens()).isNull();
        assertThat(nl.outputTokens()).isNull();
        assertThat(noLabel.tokenSplit()).isFalse();
    }

    @Test
    void 기간_30일이면_앞_16일은_보존_기간_밖이고_한국_시간_날짜별로_더한다() {
        ServerAi d = ServerTransform.buildServerAi(parsedNormal(), 30, PROM_NOW, List.of());
        List<AiDay> daily = d.ai().daily();
        assertThat(daily).hasSize(30);
        assertThat(daily.stream().filter(AiDay::outOfRetention)).hasSize(16);
        assertThat(daily.get(0)).isEqualTo(new AiDay("11/3", true, null, null, null, null));
        assertThat(daily.get(29).date()).isEqualTo("12/2");
        assertThat(daily.get(29).calls()).isZero();
        assertThat(daily.get(28)).isEqualTo(new AiDay("12/1", false, 12L, 3500L, 3000L, 500L));
        assertThat(d.ai().calls()).isEqualTo(12 * 13);
        assertThat(d.ai().availableDays()).isEqualTo(14);
        assertThat(d.ai().avgMs()).isEqualTo(2400);
        assertThat(d.health()).isEqualTo(new Health(true, 0L, 0L, 45L, 84L));
        assertThat(d.latency().p95Ms()).isEqualTo(180);
        assertThat(d.latency().series()).hasSize(288);
        assertThat(d.errors()).isEqualTo(new Errors(20000L, 100L, 0.5, true));
        assertThat(d.memory().pct()).isEqualTo(50.0);
        assertThat(d.memory().usedBytes()).isEqualTo(268435456L);
        assertThat(d.memory().maxBytes()).isEqualTo(536870912L);
        assertThat(d.db()).isEqualTo(new Db(2L, 0L, 0L, 3L));
        assertThat(d.retentionDays()).isEqualTo(14);
    }

    @Test
    void 메모리_사용률은_0에서_100_사이로_자른다() {
        ServerAi d = ServerTransform.buildServerAi(Map.of(
                "memPct", parse(vector(s(Map.of(), 137.4))),
                "memPctRange", parse(matrix(l(Map.of(), List.of(new Object[]{NOW_SEC, 120}, new Object[]{NOW_SEC + 300, -3},
                        new Object[]{NOW_SEC + 600, 42.5}))))), 30, PROM_NOW, List.of());
        assertThat(d.memory().pct()).isEqualTo(100.0);
        assertThat(d.memory().series()).extracting(TimePoint::value).containsExactly(100.0, 0.0, 42.5);
        // 지금 값이 없으면 그래프 마지막 점
        ServerAi onlyRange = ServerTransform.buildServerAi(Map.of("memPctRange",
                parse(matrix(l(Map.of(), List.<Object[]>of(new Object[]{NOW_SEC, 150}))))), 30, PROM_NOW, List.of());
        assertThat(onlyRange.memory().pct()).isEqualTo(100.0);
    }

    /* ---------- 호출 ---------- */

    @Test
    void Basic_user_token으로_GET하고_오류_설명에서_토큰을_지운다() {
        FakeHttp http = new FakeHttp(prom(normalProm(), NONE));
        new PromClient(http, Duration.ofSeconds(10)).run(GRAFANA, new PromQueries.Instant("vector(1)", 1)).join();
        assertThat(http.calls.get(0).headers()).containsEntry("Authorization",
                "Basic " + AnalyticsKeys.basicAuth("99999", FAKE_GRAFANA_TOKEN));
        assertThat(http.calls.get(0).url()).startsWith(FAKE_PROM_URL + "/api/v1/query?");
        String bad = "{\"status\":\"error\",\"errorType\":\"bad_data\",\"error\":\"parse error near " + FAKE_GRAFANA_TOKEN + "\"}";
        FakeHttp failing = new FakeHttp(c -> status(400, bad));
        Throwable e = catchCause(() -> new PromClient(failing, Duration.ofSeconds(10))
                .run(GRAFANA, new PromQueries.Instant("vector(1)", 1)).join());
        GrafanaException g = (GrafanaException) e;
        assertThat(g.kind()).isEqualTo("upstream");
        assertThat(g.detail()).isEqualTo("bad_data: parse error near [숨김]");
        assertThat(ServerAiService.failureLine("p95Range", g)).doesNotContain(FAKE_GRAFANA_TOKEN);
    }

    private static Throwable catchCause(Runnable r) {
        try {
            r.run();
        } catch (CompletionException e) {
            return e.getCause();
        }
        throw new AssertionError("실패해야 함");
    }

    @Test
    void 인증_실패는_unauthorized_연결_실패는_network이고_메시지에_토큰이_없다() {
        Throwable e401 = catchCause(() -> new PromClient(new FakeHttp(c -> status(401, PROM_UNAUTHORIZED)), Duration.ofSeconds(10))
                .run(GRAFANA, new PromQueries.Instant("up", 1)).join());
        assertThat(((GrafanaException) e401).kind()).isEqualTo("unauthorized");
        assertThat(((GrafanaException) e401).status()).isEqualTo(401);
        Throwable net = catchCause(() -> new PromClient(new FakeHttp(c -> AnalyticsFakes.connectFails(FAKE_GRAFANA_TOKEN)),
                Duration.ofSeconds(10)).run(GRAFANA, new PromQueries.Instant("up", 1)).join());
        assertThat(((GrafanaException) net).kind()).isEqualTo("network");
        assertThat(net.getMessage()).doesNotContain(FAKE_GRAFANA_TOKEN);
    }

    /* ---------- 묶음 ---------- */

    @Test
    void 키가_없으면_missing이고_Grafana를_부르지_않는다() {
        FakeHttp http = new FakeHttp(prom(normalProm(), NONE));
        assertThat(service(http, new GrafanaMissing(), Duration.ofSeconds(10)).get(30, false))
                .isEqualTo(new ServerAiFailed(ApiError.of("missing")));
        assertThat(http.calls).isEmpty();
    }

    @Test
    void 조회_전부를_부르고_60초_캐시_새로_받기는_30초가_지나야_다시_부른다() {
        FakeHttp http = new FakeHttp(prom(normalProm(), NONE));
        ServerAiService svc = service(http);
        ServerAiOk a = (ServerAiOk) svc.get(30, false);
        assertThat(a.data().failed()).isEmpty();
        assertThat(http.calls).hasSize(18);
        assertThat(http.calls).allSatisfy(c -> assertThat(AnalyticsFakes.promName(c.url())).isNotNull());
        clock.advance(Duration.ofSeconds(10));
        assertThat(((ServerAiOk) svc.get(30, false)).cached()).isTrue();
        assertThat(((ServerAiOk) svc.get(30, true)).cached()).isTrue();
        assertThat(http.calls).hasSize(18);
        clock.advance(Duration.ofSeconds(20));
        assertThat(((ServerAiOk) svc.get(30, true)).cached()).isFalse();
        assertThat(http.calls).hasSize(36);
    }

    @Test
    void 인증_실패와_일부_실패도_30초_캐시한다() {
        FakeHttp http = new FakeHttp(c -> status(401, PROM_UNAUTHORIZED));
        ServerAiService svc = service(http);
        svc.get(30, false);
        clock.advance(Duration.ofSeconds(29));
        assertThat(svc.get(30, false)).isEqualTo(new ServerAiFailed(new ApiError("unauthorized", 401, null)));
        assertThat(http.calls).hasSize(18);
        http.set(prom(normalProm(), Map.of("p95Range", c -> status(422, PROM_FAKE_FAILURE))));
        clock.advance(Duration.ofSeconds(1));
        assertThat(((ServerAiOk) svc.get(30, false)).data().failed()).containsExactly("latency");
        assertThat(http.calls).hasSize(36);
        clock.advance(Duration.ofSeconds(29));
        assertThat(((ServerAiOk) svc.get(30, false)).cached()).isTrue();
        clock.advance(Duration.ofSeconds(1));
        svc.get(30, false);
        assertThat(http.calls).hasSize(54);
    }

    @Test
    void 실패를_캐시한_뒤_만료되면_다시_조회해_성공으로_바뀌고_60초_캐시한다() {
        FakeHttp http = new FakeHttp(c -> status(401, PROM_UNAUTHORIZED));
        ServerAiService svc = service(http);
        assertThat(svc.get(30, false)).isInstanceOf(ServerAiFailed.class);
        http.set(prom(normalProm(), NONE));
        clock.advance(Duration.ofSeconds(29));
        // 실패 캐시 안에서는 (새로 받기가 아니면) 다시 부르지 않는다
        assertThat(svc.get(30, false)).isInstanceOf(ServerAiFailed.class);
        assertThat(http.calls).hasSize(18);
        clock.advance(Duration.ofSeconds(1));
        ServerAiOk fresh = (ServerAiOk) svc.get(30, false);
        assertThat(fresh.cached()).isFalse();
        assertThat(fresh.data().failed()).isEmpty();
        assertThat(http.calls).hasSize(36);
        clock.advance(Duration.ofSeconds(59));
        assertThat(((ServerAiOk) svc.get(30, false)).cached()).isTrue();
        assertThat(http.calls).hasSize(36);
        clock.advance(Duration.ofSeconds(1));
        svc.get(30, false);
        assertThat(http.calls).hasSize(54);
    }

    @Test
    void 연결_확인_실패도_30초_캐시하고_새로_받기면_바로_다시_부른다() {
        FakeHttp http = new FakeHttp(c -> AnalyticsFakes.connectFails(FAKE_GRAFANA_TOKEN));
        ServerAiService svc = service(http);
        assertThat(svc.getStatus(false).check()).isInstanceOf(AnalyticsResponses.CheckFailed.class);
        clock.advance(Duration.ofSeconds(29));
        svc.getStatus(false);
        assertThat(http.calls).hasSize(1);
        assertThat(logs).containsExactly("[admin-analytics] Grafana 조회 실패 ping: network · IOException");
        svc.getStatus(true);
        assertThat(http.calls).hasSize(2);
    }

    @Test
    void 실패_캐시는_새로_받기면_5초_뒤_다시_조회하고_성공_캐시는_30초_안이면_그대로_준다() {
        FakeHttp http = new FakeHttp(c -> AnalyticsFakes.connectFails(FAKE_GRAFANA_TOKEN));
        ServerAiService svc = service(http);
        assertThat(svc.get(30, false)).isInstanceOf(ServerAiFailed.class);
        assertThat(http.calls).hasSize(18);
        http.set(prom(normalProm(), NONE));
        clock.advance(Duration.ofSeconds(4));
        assertThat(svc.get(30, true)).isInstanceOf(ServerAiFailed.class);
        assertThat(http.calls).hasSize(18);
        clock.advance(Duration.ofSeconds(1));
        assertThat(((ServerAiOk) svc.get(30, true)).cached()).isFalse();
        assertThat(http.calls).hasSize(36);
        clock.advance(Duration.ofSeconds(29));
        assertThat(((ServerAiOk) svc.get(30, true)).cached()).isTrue();
        assertThat(http.calls).hasSize(36);
    }

    @Test
    void 묶음_하나만_429인_일부_실패는_새로_받기여도_30초_동안_다시_부르지_않는다() {
        FakeHttp http = new FakeHttp(prom(normalProm(), Map.of("p95Range", c -> status(429, PROM_FAKE_FAILURE))));
        ServerAiService svc = service(http);
        assertThat(((ServerAiOk) svc.get(30, false)).data().failed()).containsExactly("latency");
        clock.advance(Duration.ofSeconds(29));
        svc.get(30, true);
        assertThat(http.calls).hasSize(18);
        clock.advance(Duration.ofSeconds(1));
        svc.get(30, true);
        assertThat(http.calls).hasSize(36);
    }

    @Test
    void 인증_실패는_새로_받기여도_30초_동안_다시_부르지_않는다() {
        FakeHttp http = new FakeHttp(c -> status(401, PROM_UNAUTHORIZED));
        ServerAiService svc = service(http);
        svc.get(30, false);
        clock.advance(Duration.ofSeconds(29));
        svc.get(30, true);
        assertThat(http.calls).hasSize(18);
    }

    @Test
    void 응답_본문이_상한을_넘으면_upstream() {
        FakeHttp http = new FakeHttp(c -> CompletableFuture.failedFuture(new AnalyticsHttp.BodyTooLargeException()));
        assertThat(service(http).get(7, false)).isEqualTo(new ServerAiFailed(ApiError.of("upstream")));
    }

    @Test
    void 조회_하나가_실패하면_그_카드_묶음만_실패() {
        ServerAiService svc = service(new FakeHttp(prom(normalProm(), Map.of("p95Range", c -> status(422, PROM_FAKE_FAILURE)))));
        ServerAiOk r = (ServerAiOk) svc.get(7, false);
        assertThat(r.data().failed()).containsExactly("latency");
        assertThat(r.data().health().up()).isTrue();
        assertThat(r.data().errors().ratePct()).isEqualTo(0.5);
        assertThat(logs).containsExactly("[admin-analytics] Grafana 조회 실패 p95Range: upstream · 422 · bad_data: fake failure");
    }

    @Test
    void 인증_실패면_화면_전체가_연결_실패() {
        ServerAiService svc = service(new FakeHttp(c -> status(401, PROM_UNAUTHORIZED)));
        assertThat(svc.get(30, false)).isEqualTo(new ServerAiFailed(new ApiError("unauthorized", 401, null)));
    }

    @Test
    void 네트워크_실패와_시간_초과도_연결_실패() {
        assertThat(service(new FakeHttp(c -> AnalyticsFakes.connectFails(FAKE_GRAFANA_TOKEN))).get(30, false))
                .isEqualTo(new ServerAiFailed(ApiError.of("network")));
        ServerAiResponse slow = service(new FakeHttp(c -> new CompletableFuture<>()), OK, Duration.ofMillis(100)).get(30, false);
        assertThat(slow).isEqualTo(new ServerAiFailed(ApiError.of("network")));
        assertThat(String.join("\n", logs)).doesNotContain(FAKE_GRAFANA_TOKEN);
    }

    @Test
    void 지표가_하나도_없으면_실패가_아니라_데이터_없음() {
        ServerAiOk r = (ServerAiOk) service(new FakeHttp(prom(Map.of(), NONE))).get(30, false);
        assertThat(r.data().failed()).isEmpty();
        assertThat(r.data().health().up()).isNull();
    }

    @Test
    void 연결_상태는_키_없음_연결됨_인증_실패() {
        GrafanaStatus missing = service(new FakeHttp(prom(normalProm(), NONE)), new GrafanaMissing(), Duration.ofSeconds(10))
                .getStatus(false);
        assertThat(missing.keyFileFound()).isFalse();
        assertThat(missing.configured()).isFalse();
        assertThat(missing.check()).isNull();
        GrafanaStatus ok = service(new FakeHttp(prom(normalProm(), NONE))).getStatus(false);
        assertThat(ok.configured()).isTrue();
        assertThat(ok.url()).isEqualTo(FAKE_PROM_URL);
        assertThat(ok.check()).isEqualTo(new AnalyticsResponses.GrafanaCheckOk("2026-12-02T03:00:00.000Z"));
        GrafanaStatus bad = service(new FakeHttp(c -> status(401, PROM_UNAUTHORIZED))).getStatus(false);
        assertThat(bad.check()).isEqualTo(new AnalyticsResponses.CheckFailed("2026-12-02T03:00:00.000Z",
                new ApiError("unauthorized", 401, null)));
        assertThat(json(bad)).doesNotContain(FAKE_GRAFANA_TOKEN);
    }

    @Test
    void 응답_JSON의_필드_이름은_trova_admin_계약과_같다() {
        ServerAiOk r = (ServerAiOk) service(new FakeHttp(prom(normalProm(), NONE))).get(30, false);
        JsonNode n =AnalyticsFakes.JSON.readTree(json(r));
        assertThat(n.propertyNames()).containsExactlyInAnyOrder("ok", "data", "fetchedAt", "cached");
        assertThat(n.get("fetchedAt").asString()).isEqualTo("2026-12-02T03:00:00.000Z");
        assertThat(n.get("data").propertyNames()).containsExactlyInAnyOrder("period", "failed", "retentionDays", "health",
                "latency", "errors", "memory", "db", "ai");
        assertThat(n.get("data").get("health").propertyNames()).containsExactlyInAnyOrder("up", "downs24h", "downMinutes24h",
                "certDays", "probeMs");
        assertThat(n.get("data").get("latency").propertyNames()).containsExactlyInAnyOrder("p95Ms", "series");
        assertThat(n.get("data").get("latency").get("series").get(0).propertyNames()).containsExactlyInAnyOrder("label", "value");
        assertThat(n.get("data").get("errors").propertyNames()).containsExactlyInAnyOrder("total", "errors5xx", "ratePct", "byStatus");
        assertThat(n.get("data").get("memory").propertyNames()).containsExactlyInAnyOrder("pct", "usedBytes", "maxBytes", "series");
        assertThat(n.get("data").get("db").propertyNames()).containsExactlyInAnyOrder("active", "pending", "timeouts24h", "threads");
        assertThat(n.get("data").get("ai").propertyNames()).containsExactlyInAnyOrder("calls", "avgMs", "tokens", "inputTokens",
                "outputTokens", "tokenSplit", "daily", "availableDays");
        assertThat(n.get("data").get("ai").get("daily").get(0).toString())
                .isEqualTo("{\"date\":\"11/3\",\"outOfRetention\":true,\"calls\":null,\"tokens\":null,\"inputTokens\":null,\"outputTokens\":null}");
        assertThat(json(new ServerAiFailed(ApiError.of("missing")))).isEqualTo("{\"ok\":false,\"error\":{\"kind\":\"missing\"}}");
        GrafanaStatus st = service(new FakeHttp(prom(normalProm(), NONE)), new GrafanaMissing(), Duration.ofSeconds(10)).getStatus(false);
        assertThat(AnalyticsFakes.JSON.readTree(json(st)).propertyNames()).containsExactlyInAnyOrder("keyFile", "keyFileFound",
                "configured", "url", "missing", "check");
    }
}

package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaConfig;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogConfig;
import com.trova.backend.admin.analytics.PromQueries.Planned;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.IntFunction;

/** 테스트용 가짜 PostHog·Grafana(trova-admin server/fixtures.ts·promFixtures.ts와 같은 입력). */
final class AnalyticsFakes {

    private AnalyticsFakes() {
    }

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String FAKE_KEY = "phx_TEST_SECRET_KEY_123456";
    static final PostHogConfig POSTHOG = new PostHogConfig(FAKE_KEY, "12345", "https://eu.posthog.com", List.of());

    static final String FAKE_GRAFANA_TOKEN = "glc_TEST_GRAFANA_TOKEN_abcdef123456";
    static final String FAKE_PROM_URL = "https://prometheus-test.grafana.net/api/prom";
    static final GrafanaConfig GRAFANA = new GrafanaConfig(FAKE_PROM_URL, "99999", FAKE_GRAFANA_TOKEN);
    /** 2026-12-02 12:00 KST */
    static final Instant PROM_NOW = Instant.parse("2026-12-02T03:00:00Z");
    static final long NOW_SEC = PROM_NOW.getEpochSecond();

    /** 2026-12-01 18:00 KST(대시보드 테스트 시각) */
    static final Instant DASH_NOW = Instant.parse("2026-12-01T09:00:00Z");

    static String json(Object o) {
        return JSON.writeValueAsString(o);
    }

    /* ---------- HTTP ---------- */

    record Call(String url, Map<String, String> headers, String body) {
    }

    static final class FakeHttp implements AnalyticsHttp {

        final List<Call> calls = new CopyOnWriteArrayList<>();
        private volatile Function<Call, CompletableFuture<Result>> handler;

        FakeHttp(Function<Call, CompletableFuture<Result>> handler) {
            this.handler = handler;
        }

        void set(Function<Call, CompletableFuture<Result>> handler) {
            this.handler = handler;
        }

        @Override
        public CompletableFuture<Result> send(String url, Map<String, String> headers, String body) {
            Call c = new Call(url, headers, body);
            calls.add(c);
            return handler.apply(c);
        }
    }

    static CompletableFuture<AnalyticsHttp.Result> ok(String body) {
        return CompletableFuture.completedFuture(new AnalyticsHttp.Result(200, body));
    }

    static CompletableFuture<AnalyticsHttp.Result> status(int status, String body) {
        return CompletableFuture.completedFuture(new AnalyticsHttp.Result(status, body));
    }

    static CompletableFuture<AnalyticsHttp.Result> connectFails(String secret) {
        return CompletableFuture.failedFuture(new IOException("connect ECONNREFUSED (key " + secret + ")"));
    }

    /* ---------- PostHog ---------- */

    @SafeVarargs
    static String table(Map<String, Object>... rows) {
        List<String> columns = rows.length == 0 ? List.of() : new ArrayList<>(rows[0].keySet());
        List<List<Object>> results = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            List<Object> values = new ArrayList<>();
            columns.forEach(c -> values.add(r.get(c)));
            results.add(values);
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("columns", columns);
        t.put("results", results);
        return json(t);
    }

    /** 순서를 지키는 행: row("a", 1, "b", 2) */
    static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** 데이터가 거의 없는 상황(가짜 값): 11/26 하루에 이벤트 40건, 세션 이벤트 없음 */
    static Map<String, String> sparseTables() {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("overview", table(row("dau", 0, "dau_prev", 0, "wau", 4, "wau_prev", 0, "real_events", 40, "real_events_90", 40,
                "qa_events_90", 0, "qa_devices", 0, "total_90", 40, "first_event", "2026-11-26 09:00:00",
                "last_event", "2026-11-26 17:00:00", "today", "2026-12-01")));
        t.put("retention", table(row("d0", "2026-11-26", "size", 4, "e1", 4, "r1", 0, "e7", 0, "r7", 0, "e30", 0, "r30", 0,
                "today", "2026-12-01")));
        t.put("sessionsBg", table());
        t.put("sessionsId", table());
        t.put("features", table(
                row("event", "video_analysis_requested", "cnt", 12, "users", 4, "qa_cnt", 0, "qa_users", 0, "ever", 12),
                row("event", "trip_created", "cnt", 8, "users", 4, "qa_cnt", 0, "qa_users", 0, "ever", 8),
                row("event", "share_link_created", "cnt", 2, "users", 2, "qa_cnt", 0, "qa_users", 0, "ever", 2)));
        t.put("funnel", table(row("is_qa", 0, "s1", 4, "s2", 4, "s3", 4, "s4", 2)));
        return t;
    }

    /** 요청 body의 name(trova-backend:<쿼리 이름>) */
    static String queryName(Call c) {
        Map<?, ?> body = JSON.readValue(c.body(), Map.class);
        return String.valueOf(body.get("name")).replace("trova-backend:", "");
    }

    /** 이름별 표로 답하는 가짜 PostHog. fail: 이 이름만 다른 응답 */
    static Function<Call, CompletableFuture<AnalyticsHttp.Result>> posthog(
            Map<String, String> tables, Map<String, Function<Call, CompletableFuture<AnalyticsHttp.Result>>> fail) {
        return c -> {
            String name = queryName(c);
            if (fail.containsKey(name)) {
                return fail.get(name).apply(c);
            }
            return ok(tables.getOrDefault(name, "{\"columns\":[],\"results\":[]}"));
        };
    }

    /* ---------- Prometheus ---------- */

    static Map<String, Object> promBody(String resultType, List<Map<String, Object>> result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("resultType", resultType);
        data.put("result", result);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("status", "success");
        b.put("data", data);
        return b;
    }

    record Sample(Map<String, String> metric, Object value) {
    }

    record Line(Map<String, String> metric, List<Object[]> values) {
    }

    static String str(Object v) {
        if (v instanceof Double d && d == Math.rint(d) && !Double.isInfinite(d)) {
            return String.valueOf(d.longValue());
        }
        return String.valueOf(v);
    }

    static String vector(Sample... rows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Sample s : rows) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("metric", s.metric());
            r.put("value", List.of(NOW_SEC, str(s.value())));
            result.add(r);
        }
        return json(promBody("vector", result));
    }

    static String matrix(Line... rows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Line l : rows) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("metric", l.metric());
            List<List<Object>> values = new ArrayList<>();
            for (Object[] p : l.values()) {
                values.add(List.of(p[0], str(p[1])));
            }
            r.put("values", values);
            result.add(r);
        }
        return json(promBody("matrix", result));
    }

    static Sample s(Map<String, String> metric, Object v) {
        return new Sample(metric, v);
    }

    static Line l(Map<String, String> metric, List<Object[]> values) {
        return new Line(metric, values);
    }

    static final String EMPTY_VECTOR = json(promBody("vector", List.of()));
    static final String EMPTY_MATRIX = json(promBody("matrix", List.of()));

    /** start부터 step 간격으로 n개 점 */
    static List<Object[]> series(long start, long step, int n, IntFunction<Object> f) {
        List<Object[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new Object[]{start + i * step, f.apply(i)});
        }
        return out;
    }

    /** 한 시간 단위 AI 점: 최근 14일, 하루에 정오 한 시간만 값이 있음 */
    static List<Object[]> hourly(int perDay) {
        return series(NOW_SEC - 14 * 24 * 3600 + 3600, 3600, 14 * 24, i -> (i + 1) % 24 == 4 ? perDay : 0);
    }

    /** 정상 상황: 서버 정상, 다운 0번, 인증서 45일, p95 180ms, 5xx 0.5% */
    static Map<String, String> normalProm() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("healthNow", vector(s(Map.of(), 1)));
        m.put("healthRange", matrix(l(Map.of(), series(NOW_SEC - 86400, 60, 1441, i -> 1))));
        m.put("certExpiry", vector(s(Map.of(), NOW_SEC + 45.5 * 86400)));
        m.put("probeMs", vector(s(Map.of(), 0.0842)));
        m.put("p95Range", matrix(l(Map.of(), series(NOW_SEC - 86400, 300, 289, i -> i == 5 ? "NaN" : 0.15 + (i % 10) * 0.005))));
        m.put("p95Day", vector(s(Map.of(), 0.18)));
        m.put("reqByStatus", vector(s(Map.of("status", "200"), 19000), s(Map.of("status", "404"), 900),
                s(Map.of("status", "500"), 80), s(Map.of("status", "503"), 20)));
        m.put("memPctRange", matrix(l(Map.of(), series(NOW_SEC - 86400, 300, 289, i -> 40 + (i % 20)))));
        m.put("memPct", vector(s(Map.of(), 50)));
        m.put("memUsed", vector(s(Map.of(), 268435456)));
        m.put("memMax", vector(s(Map.of(), 536870912)));
        m.put("dbActive", vector(s(Map.of(), 2)));
        m.put("dbPending", vector(s(Map.of(), 0)));
        m.put("dbTimeouts", vector(s(Map.of(), 0)));
        m.put("threads", vector(s(Map.of(), 3)));
        m.put("aiCalls", matrix(l(Map.of(), hourly(12))));
        m.put("aiTokens", matrix(l(Map.of("gen_ai_token_type", "input"), hourly(3000)),
                l(Map.of("gen_ai_token_type", "output"), hourly(500)),
                l(Map.of("gen_ai_token_type", "total"), hourly(3500))));
        m.put("aiAvg", vector(s(Map.of(), 2.4)));
        return m;
    }

    /** 주소(query·query_range + PromQL) → serverQueries 이름("ping" = 연결 확인, null = 모름) */
    static String promName(String url) {
        URI u = URI.create(url);
        String kind = u.getPath().endsWith("/query_range") ? "range" : "instant";
        String expr = "";
        for (String part : u.getRawQuery().split("&")) {
            if (part.startsWith("query=")) {
                expr = URLDecoder.decode(part.substring(6), StandardCharsets.UTF_8);
            }
        }
        if (PromQueries.PING_EXPR.equals(expr)) {
            return "ping";
        }
        for (int p : new int[]{7, 30, 90}) {
            for (Map.Entry<String, Planned> e : PromQueries.serverQueries(p, PROM_NOW).entrySet()) {
                String k = e.getValue().query() instanceof PromQueries.Range ? "range" : "instant";
                if (k.equals(kind) && e.getValue().query().expr().equals(expr)) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    /** 이름별 본문으로 답하는 가짜 Prometheus. 없는 이름은 빈 결과 */
    static Function<Call, CompletableFuture<AnalyticsHttp.Result>> prom(
            Map<String, String> bodies, Map<String, Function<Call, CompletableFuture<AnalyticsHttp.Result>>> fail) {
        return c -> {
            String name = promName(c.url());
            if (name != null && fail.containsKey(name)) {
                return fail.get(name).apply(c);
            }
            if ("ping".equals(name)) {
                return ok(vector(s(Map.of(), 1)));
            }
            if (name != null && bodies.containsKey(name)) {
                return ok(bodies.get(name));
            }
            return ok(c.url().contains("/query_range") ? EMPTY_MATRIX : EMPTY_VECTOR);
        };
    }

    static final String PROM_FAKE_FAILURE = "{\"status\":\"error\",\"errorType\":\"bad_data\",\"error\":\"fake failure\"}";
    static final String PROM_UNAUTHORIZED = "{\"status\":\"error\",\"errorType\":\"unauthorized\",\"error\":\"invalid token\"}";

    /* ---------- 시계 ---------- */

    static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

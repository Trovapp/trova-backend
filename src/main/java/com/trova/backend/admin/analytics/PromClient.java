package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaConfig;
import com.trova.backend.admin.analytics.PromQueries.PromQuery;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Grafana Cloud Prometheus HTTP API 호출: GET {url}/api/v1/query · query_range, Basic(user:token)
 * (trova-admin server/prom.ts를 옮김). 오류에 토큰이나 응답 본문을 그대로 넣지 않는다.
 */
final class PromClient {

    /** 시계열 하나: 라벨 + (시각 초, 값). NaN·Inf는 null */
    record Point(double t, Double v) {
    }

    record Series(Map<String, String> metric, List<Point> points) {
    }

    private final AnalyticsHttp http;
    private final Duration timeout;

    PromClient(AnalyticsHttp http, Duration timeout) {
        this.http = http;
        this.timeout = timeout;
    }

    static String promUrl(GrafanaConfig cfg, PromQuery q) {
        String query = "query=" + URLEncoder.encode(q.expr(), StandardCharsets.UTF_8);
        if (q instanceof PromQueries.Instant i) {
            return cfg.url() + "/api/v1/query?" + query + "&time=" + i.time();
        }
        PromQueries.Range r = (PromQueries.Range) q;
        return cfg.url() + "/api/v1/query_range?" + query + "&start=" + r.start() + "&end=" + r.end() + "&step=" + r.step();
    }

    CompletableFuture<List<Series>> run(GrafanaConfig cfg, PromQuery q) {
        String basic = AnalyticsKeys.basicAuth(cfg.user(), cfg.token());
        Map<String, String> headers = Map.of("Authorization", "Basic " + basic, "Accept", "application/json");
        CompletableFuture<AnalyticsHttp.Result> sent;
        try {
            sent = http.send(promUrl(cfg, q), headers, null);
        } catch (RuntimeException e) {
            sent = CompletableFuture.failedFuture(e);
        }
        List<String> secrets = List.of(cfg.token(), basic);
        return sent.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).handle((res, ex) -> {
            if (ex != null) {
                // 로그에는 원인 클래스 이름만(설정 오류·시간 초과 구분용). 메시지는 토큰이 섞일 수 있어 넣지 않는다
                if (AnalyticsHttp.unwrap(ex) instanceof AnalyticsHttp.BodyTooLargeException) {
                    throw new GrafanaException("upstream", null, "응답이 너무 큼");
                }
                throw new GrafanaException("network", null, AnalyticsHttp.causeName(ex));
            }
            Object body = parse(res.body());
            if (!res.ok()) {
                String kind = res.status() == 401 || res.status() == 403 ? "unauthorized" : "upstream";
                throw new GrafanaException(kind, res.status(), cleanDetail(body, secrets));
            }
            try {
                return parsePromBody(body);
            } catch (GrafanaException e) {
                throw new GrafanaException("upstream", res.status(), cleanDetail(body, secrets));
            }
        });
    }

    private static Object parse(String text) {
        try {
            return PostHogClient.JSON.readValue(text, Object.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static Double promValue(Object v) {
        double n;
        if (v instanceof Number x) {
            n = x.doubleValue();
        } else if (v instanceof String s) {
            try {
                n = Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return Double.isFinite(n) ? n : null;
    }

    private static Point point(Object p) {
        if (p instanceof List<?> l && l.size() >= 2) {
            Double t = promValue(l.get(0));
            return new Point(t == null ? Double.NaN : t, promValue(l.get(1)));
        }
        return new Point(Double.NaN, null);
    }

    /** Prometheus 응답 본문 → 시계열 목록. vector·matrix·scalar 모두 같은 모양으로 */
    static List<Series> parsePromBody(Object body) {
        if (!(body instanceof Map<?, ?> b) || !"success".equals(b.get("status")) || !(b.get("data") instanceof Map<?, ?> data)) {
            throw new GrafanaException("upstream", 200, null);
        }
        Object resultType = data.get("resultType");
        Object result = data.get("result");
        if ("scalar".equals(resultType)) {
            return List.of(new Series(Map.of(), List.of(point(result))));
        }
        if (!(result instanceof List<?> rows)) {
            throw new GrafanaException("upstream", 200, null);
        }
        List<Series> out = new ArrayList<>();
        for (Object r : rows) {
            Map<?, ?> s = r instanceof Map<?, ?> m ? m : Map.of();
            Map<String, String> metric = new LinkedHashMap<>();
            if (s.get("metric") instanceof Map<?, ?> mm) {
                mm.forEach((k, v) -> metric.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
            }
            List<Point> points = new ArrayList<>();
            if (s.get("values") instanceof List<?> values) {
                values.forEach(p -> points.add(point(p)));
            } else if (s.containsKey("value")) {
                points.add(point(s.get("value")));
            }
            out.add(new Series(metric, points));
        }
        return out;
    }

    static String cleanDetail(Object body, List<String> secrets) {
        if (!(body instanceof Map<?, ?> b)) {
            return null;
        }
        String joined = Stream.of(b.get("errorType"), b.get("error"))
                .filter(x -> x instanceof String s && !s.isBlank())
                .map(String::valueOf)
                .collect(Collectors.joining(": "));
        if (joined.isEmpty()) {
            return null;
        }
        String s = AnalyticsKeys.redact(joined.replaceAll("\\s+", " ").trim(), secrets);
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}

package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogConfig;
import tools.jackson.databind.json.JsonMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * PostHog 쿼리 API 호출: POST {host}/api/projects/{id}/query/ (HogQL, trova-admin posthog.ts와 같게).
 * 오류에는 키나 응답 본문을 넣지 않고, 서버 로그용 code·detail만 키를 지운 한 줄로 남긴다.
 */
final class PostHogClient {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final AnalyticsHttp http;
    private final Duration timeout;

    PostHogClient(AnalyticsHttp http, Duration timeout) {
        this.http = http;
        this.timeout = timeout;
    }

    static String queryUrl(PostHogConfig cfg) {
        return cfg.host() + "/api/projects/" + URLEncoder.encode(cfg.projectId(), StandardCharsets.UTF_8) + "/query/";
    }

    /** HogQL 한 번 실행 → 열 이름을 키로 한 행 목록. 실패는 PostHogException(CompletionException에 싸여) */
    CompletableFuture<List<Map<String, Object>>> run(PostHogConfig cfg, String sql, String name) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", Map.of("kind", "HogQLQuery", "query", sql));
        payload.put("name", "trova-backend:" + name);
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer " + cfg.apiKey(),
                "Content-Type", "application/json");
        CompletableFuture<AnalyticsHttp.Result> sent;
        try {
            sent = http.send(queryUrl(cfg), headers, JSON.writeValueAsString(payload));
        } catch (RuntimeException e) {
            sent = CompletableFuture.failedFuture(e);
        }
        return sent.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).handle((res, ex) -> {
            if (ex != null) {
                // 로그에는 원인 클래스 이름만(설정 오류·시간 초과 구분용). 메시지는 키가 섞일 수 있어 넣지 않는다
                if (AnalyticsHttp.unwrap(ex) instanceof AnalyticsHttp.BodyTooLargeException) {
                    throw new PostHogException("upstream", null, null, "응답이 너무 큼");
                }
                throw new PostHogException("network", null, null, AnalyticsHttp.causeName(ex));
            }
            return toRowsOrThrow(res, cfg.apiKey());
        });
    }

    private static List<Map<String, Object>> toRowsOrThrow(AnalyticsHttp.Result res, String apiKey) {
        if (!res.ok()) {
            Map<String, Object> body = parseObject(res.body());
            String kind = res.status() == 401 || res.status() == 403 ? "unauthorized" : "upstream";
            throw new PostHogException(kind, res.status(), clean(body.get("code"), 80, apiKey),
                    clean(body.get("detail"), 300, apiKey));
        }
        Object parsed;
        try {
            parsed = JSON.readValue(res.body(), Object.class);
        } catch (RuntimeException e) {
            throw new PostHogException("upstream", res.status(), null, null);
        }
        return toRows(parsed);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> toRows(Object body) {
        if (!(body instanceof Map<?, ?> b) || !(b.get("results") instanceof List<?> results)) {
            throw new PostHogException("upstream", 200, null, null);
        }
        List<?> cols = b.get("columns") instanceof List<?> c ? c : List.of();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object r : results) {
            Map<String, Object> row = new LinkedHashMap<>();
            if (r instanceof List<?> values) {
                for (int i = 0; i < values.size(); i++) {
                    String col = i < cols.size() && cols.get(i) != null ? String.valueOf(cols.get(i)) : String.valueOf(i);
                    row.put(col, values.get(i));
                }
            }
            rows.add(row);
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseObject(String text) {
        try {
            Object o = JSON.readValue(text, Object.class);
            return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** 한 줄로, 길이 제한, 키가 섞였으면 지움 */
    static String clean(Object v, int max, String secret) {
        if (!(v instanceof String s) || s.isBlank()) {
            return null;
        }
        String out = s.replaceAll("\\s+", " ").trim();
        out = AnalyticsKeys.redact(out, List.of(secret));
        return out.length() > max ? out.substring(0, max) + "…" : out;
    }
}

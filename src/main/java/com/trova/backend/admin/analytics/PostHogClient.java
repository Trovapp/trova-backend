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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * PostHog 쿼리 API 호출: POST {host}/api/projects/{id}/query/ (HogQL, trova-admin posthog.ts와 같게).
 * 오류에는 키나 응답 본문을 넣지 않고, 서버 로그용 code·detail만 키를 지운 한 줄로 남긴다.
 */
final class PostHogClient {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** PostHog 쿼리 API의 프로젝트당 동시 실행 한도(공식 문서, ADR 0069 §3). 넘으면 PostHog 쪽에서 최대 30초 줄을 선다. */
    static final int DEFAULT_MAX_CONCURRENT = 3;

    private final AnalyticsHttp http;
    private final Duration timeout;
    private final Semaphore slots;
    private final Duration waitLimit;

    /**
     * @param maxConcurrent 이 서버가 PostHog에 동시에 보내는 쿼리 수. 나머지는 이 서버 안에서 순서대로 기다린다.
     */
    PostHogClient(AnalyticsHttp http, Duration timeout, int maxConcurrent) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be >= 1");
        }
        this.http = http;
        this.timeout = timeout;
        this.slots = new Semaphore(maxConcurrent, true);
        this.waitLimit = waitLimit(timeout, maxConcurrent);
    }

    /**
     * 자리를 기다리는 최대 시간. 시간 제한은 실제로 보낸 뒤부터 세므로 기다림이 쿼리 시간 제한을 깎지 않는다.
     * 보낸 쿼리는 시간 제한 안에 반드시 끝나 자리를 돌려주므로, 한 기간 묶음(6개)이 앞 차례를 모두 기다려도
     * 남는 길이(차례 수 × 시간 제한)로 잡는다. 동시 3개면 2차례 = 시간 제한의 2배. 한 기간 조회 전체는 최대 이만큼 + 시간 제한.
     */
    static Duration waitLimit(Duration timeout, int maxConcurrent) {
        int rounds = (PostHogQueries.QUERY_SECTION.size() + maxConcurrent - 1) / maxConcurrent;
        return timeout.multipliedBy(rounds);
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
        // 프로젝트당 동시 실행 한도: 자리가 날 때까지 이 서버 안에서 기다린다(요청 스레드에서, 공정 순서)
        try {
            if (!slots.tryAcquire(waitLimit.toMillis(), TimeUnit.MILLISECONDS)) {
                return CompletableFuture.failedFuture(new PostHogException("network", null, null, "동시 실행 자리 대기 시간 초과"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CompletableFuture.failedFuture(new PostHogException("network", null, null, "InterruptedException"));
        }
        CompletableFuture<AnalyticsHttp.Result> sent;
        try {
            sent = http.send(queryUrl(cfg), headers, JSON.writeValueAsString(payload));
        } catch (RuntimeException e) {
            sent = CompletableFuture.failedFuture(e);
        }
        // 시간 제한은 보낸 뒤부터. 성공·실패·시간 초과 어느 쪽으로 끝나도 자리를 한 번 돌려준다
        CompletableFuture<AnalyticsHttp.Result> timed = sent.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
        timed.whenComplete((res, ex) -> slots.release());
        return timed.handle((res, ex) -> {
            if (ex != null) {
                // 로그에는 원인 클래스 이름만(설정 오류·시간 초과 구분용). 메시지는 키가 섞일 수 있어 넣지 않는다
                if (AnalyticsHttp.hasCause(ex, AnalyticsHttp.BodyTooLargeException.class)) {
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

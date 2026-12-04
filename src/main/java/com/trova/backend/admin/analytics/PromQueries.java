package com.trova.backend.admin.analytics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 서버·AI 화면이 쓰는 PromQL(trova-admin server/promql.ts를 옮김 — 고칠 때는 두 곳을 같이).
 * 지표·라벨 이름은 상수로 두고, 라벨이 없으면 변환 단계에서 합계로 대체한다.
 */
final class PromQueries {

    private PromQueries() {
    }

    /** 헬스 체크(Synthetic Monitoring, 1분마다 /actuator/health) */
    static final String HEALTH_JOB = "trova-health";
    /** 운영 서버(Spring Boot actuator/prometheus) */
    static final String APP_JOB = "trova-prod";
    /** Grafana Cloud 무료 지표 보존 기간 */
    static final int RETENTION_DAYS = 14;

    static final String LABEL_STATUS = "status";
    static final String LABEL_URI = "uri";
    static final String LABEL_AREA = "area";
    static final String LABEL_INSTANCE = "instance";
    static final String LABEL_TOKEN_TYPE = "gen_ai_token_type";
    static final List<String> TOKEN_INPUT = List.of("input", "prompt");
    static final List<String> TOKEN_OUTPUT = List.of("output", "completion");

    /** 연결 확인용(지표가 없어도 인증만 확인) */
    static final String PING_EXPR = "vector(1)";

    static final long DAY = 86400;
    static final long KST_OFFSET = 9 * 3600;

    private static final String H = "job=\"" + HEALTH_JOB + "\"";
    private static final String A = "job=\"" + APP_JOB + "\"";
    private static final String API = A + "," + LABEL_URI + "!~\"/actuator.*\"";
    private static final String HEAP = A + "," + LABEL_AREA + "=\"heap\"";
    private static final String BY_INST = "sum by (" + LABEL_INSTANCE + ")";
    /** instance별 heap 사용률(%) 중 가장 높은 값. 분모는 max가 정해진(>0) 영역 */
    private static final String MEM_PCT = "max(100 * " + BY_INST + " (jvm_memory_used_bytes{" + HEAP + "}) / " + BY_INST
            + " (jvm_memory_max_bytes{" + HEAP + "} > 0))";

    sealed interface PromQuery permits Instant, Range {
        String expr();
    }

    record Instant(String expr, long time) implements PromQuery {
    }

    record Range(String expr, long start, long end, long step) implements PromQuery {
    }

    record Planned(String section, PromQuery query) {
    }

    record AiWindow(int availableDays, long start, long seconds) {
    }

    /** 한국 시간 그날 0시(초) */
    static long kstDayStart(double sec) {
        return (long) Math.floor((sec + KST_OFFSET) / DAY) * DAY - KST_OFFSET;
    }

    /** AI 일별 막대가 보는 범위: 기간 중 보존 기간 안의 날들(오늘 포함) */
    static AiWindow aiWindow(int period, long nowSec) {
        int availableDays = Math.min(period, RETENTION_DAYS);
        long start = kstDayStart(nowSec) - (availableDays - 1L) * DAY;
        return new AiWindow(availableDays, start, Math.max(3600, nowSec - start));
    }

    /** 서버·AI 화면 한 번에 부르는 조회 전부. 이름 → (묶음, PromQL), 순서 유지 */
    static Map<String, Planned> serverQueries(int period, java.time.Instant now) {
        long t = Math.floorDiv(now.toEpochMilli(), 1000);
        long dayStart = t - DAY;
        AiWindow ai = aiWindow(period, t);
        long aiStart = ai.start() + 3600;
        Map<String, Planned> q = new LinkedHashMap<>();
        // 서버 살아 있음: 여러 지역 중 하나라도 성공이면 정상(max)
        q.put("healthNow", inst("health", "max(probe_success{" + H + "})", t));
        q.put("healthRange", range("health", "max(probe_success{" + H + "})", dayStart, t, 60));
        q.put("certExpiry", inst("health", "min(probe_ssl_earliest_cert_expiry{" + H + "})", t));
        q.put("probeMs", inst("health", "avg(avg_over_time(probe_duration_seconds{" + H + "}[1h]))", t));
        // 응답 시간 p95(헬스 체크 경로 제외)
        q.put("p95Range", range("latency",
                "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{" + API + "}[5m])))", dayStart, t, 300));
        q.put("p95Day", inst("latency",
                "histogram_quantile(0.95, sum by (le) (increase(http_server_requests_seconds_bucket{" + API + "}[24h])))", t));
        // 오류율: 응답 코드별 24시간 요청 수 → 5xx 비율
        q.put("reqByStatus", inst("errors",
                "sum by (" + LABEL_STATUS + ") (increase(http_server_requests_seconds_count{" + API + "}[24h]))", t));
        // 메모리(heap). 겹친 시계열이 더해지지 않게 instance별로 계산한다
        q.put("memPctRange", range("memory", MEM_PCT, dayStart, t, 300));
        q.put("memPct", inst("memory", MEM_PCT, t));
        q.put("memUsed", inst("memory", "max(" + BY_INST + " (jvm_memory_used_bytes{" + HEAP + "}))", t));
        q.put("memMax", inst("memory", "max(" + BY_INST + " (jvm_memory_max_bytes{" + HEAP + "} > 0))", t));
        // DB 연결·작업 스레드
        q.put("dbActive", inst("db", "sum(hikaricp_connections_active{" + A + "})", t));
        q.put("dbPending", inst("db", "sum(hikaricp_connections_pending{" + A + "})", t));
        q.put("dbTimeouts", inst("db", "sum(increase(hikaricp_connections_timeout_total{" + A + "}[24h]))", t));
        q.put("threads", inst("db", "sum(executor_active_threads{" + A + "})", t));
        // AI: 한 시간 단위로 받아 한국 시간 날짜별로 더한다
        q.put("aiCalls", range("ai", "sum(increase(gen_ai_client_operation_seconds_count{" + A + "}[1h]))", aiStart, t, 3600));
        q.put("aiTokens", range("ai",
                "sum by (" + LABEL_TOKEN_TYPE + ") (increase(gen_ai_client_token_usage_total{" + A + "}[1h]))", aiStart, t, 3600));
        q.put("aiAvg", inst("ai", "sum(increase(gen_ai_client_operation_seconds_sum{" + A + "}[" + ai.seconds() + "s])) / "
                + "sum(increase(gen_ai_client_operation_seconds_count{" + A + "}[" + ai.seconds() + "s]))", t));
        return q;
    }

    private static Planned inst(String section, String expr, long t) {
        return new Planned(section, new Instant(expr, t));
    }

    private static Planned range(String section, String expr, long start, long end, long step) {
        return new Planned(section, new Range(expr, start, end, step));
    }
}

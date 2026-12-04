package com.trova.backend.admin.analytics;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 관리자 웹 지표 API의 응답 모양(ADR 0069). 로컬 관리자(trova-admin) shared/types.ts와 필드 이름·단위·null 처리를 똑같이 둔다 —
 * 관리자 웹 화면이 이 계약을 믿고 만든다. 키·비밀 값은 어떤 타입에도 들어가지 않는다.
 */
public final class AnalyticsResponses {

    private AnalyticsResponses() {
    }

    /**
     * missing: 키 없음 · incomplete: 일부 값이 빠짐 · unauthorized: 401/403 · network: 닿지 못함(시간 초과 포함) ·
     * upstream: 상대가 다른 오류를 돌려줌. status·missing은 해당할 때만 넣는다(trova-admin과 같게 빠지면 필드 자체가 없다).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApiError(String kind, Integer status, List<String> missing) {

        static ApiError of(String kind) {
            return new ApiError(kind, null, null);
        }

        static ApiError incomplete(List<String> missing) {
            return new ApiError("incomplete", null, missing);
        }
    }

    /* ---------- 사용자 지표(PostHog) ---------- */

    public record Delta(long value, long prev) {
    }

    /** 7일 재방문율(%) · eligible = 7일이 지난 첫 방문자 수 */
    public record D7(Double value, long eligible) {
    }

    public record Kpi(Delta dau, Delta wau, D7 d7, Delta newWeek) {
    }

    /** week: 첫 방문 주(월요일) YYYY-MM-DD, d1·d7·d30: 백분율 정수(null = 아직 그만큼 시간이 안 지남) */
    public record CohortRow(String week, long size, Long d1, Long d7, Long d30) {
    }

    public record FeatureRow(String key, String name, String hint, String event, long count, long users,
                             long qaCount, long qaUsers, boolean collected) {
    }

    public record FunnelStep(String key, String label, String event, long value, long qa) {
    }

    public record Bin(String label, long value) {
    }

    /** date: M/D, value: 평균 분(소수 1자리) */
    public record DailyValue(String date, double value) {
    }

    public record SessionStats(boolean collected, String source, long count, Long avgSeconds, Long prevAvgSeconds,
                               List<Bin> bins, List<DailyValue> daily) {
    }

    public record Totals(long realEvents, long realEvents90, long qaEvents90, long qaDevices, String firstEvent,
                         String lastEvent) {
    }

    public record Links(String events) {
    }

    public record Dashboard(int period, List<String> failed, String today, String mode, Kpi kpi,
                            List<CohortRow> cohorts, List<FeatureRow> features, List<FunnelStep> funnel,
                            SessionStats sessions, Totals totals, boolean qaConfigured, Links links) {
    }

    public sealed interface DashboardResponse permits DashboardOk, DashboardFailed {
    }

    public record DashboardOk(boolean ok, Dashboard data, String fetchedAt, boolean cached) implements DashboardResponse {

        DashboardOk(Dashboard data, String fetchedAt, boolean cached) {
            this(true, data, fetchedAt, cached);
        }
    }

    public record LastGood(Dashboard data, String fetchedAt) {
    }

    /** lastGood: 마지막 성공 값(없으면 null — 필드는 항상 있다) */
    public record DashboardFailed(boolean ok, ApiError error, LastGood lastGood) implements DashboardResponse {

        DashboardFailed(ApiError error, LastGood lastGood) {
            this(false, error, lastGood);
        }
    }

    public record EventSeen(String event, long count, String lastSeen) {
    }

    public record ExpectedEvent(String name, String event) {
    }

    public sealed interface PostHogCheck permits PostHogCheckOk, CheckFailed {
    }

    public record PostHogCheckOk(boolean ok, String at, List<EventSeen> events) implements PostHogCheck {

        PostHogCheckOk(String at, List<EventSeen> events) {
            this(true, at, events);
        }
    }

    /** 연결 확인 실패(PostHog·Grafana 공통) */
    public record CheckFailed(boolean ok, String at, ApiError error) implements PostHogCheck, GrafanaCheck {

        CheckFailed(String at, ApiError error) {
            this(false, at, error);
        }
    }

    /** keyFile: 키가 있는 곳 설명(서버는 파일이 아니라 환경 변수), keyFileFound: 값이 하나라도 있음, check: 키가 다 있을 때만 */
    public record StatusResponse(String keyFile, boolean keyFileFound, boolean configured, String host,
                                 String projectId, List<String> missing, boolean qaConfigured, PostHogCheck check,
                                 List<ExpectedEvent> expectedEvents) {
    }

    /* ---------- 서버·AI(Grafana Cloud Prometheus) ---------- */

    /** label: 한국 시간 HH:mm */
    public record TimePoint(String label, double value) {
    }

    public record AiDay(String date, boolean outOfRetention, Long calls, Long tokens, Long inputTokens,
                        Long outputTokens) {
    }

    public record Health(Boolean up, Long downs24h, Long downMinutes24h, Long certDays, Long probeMs) {
    }

    public record Latency(Long p95Ms, List<TimePoint> series) {
    }

    public record Errors(Long total, Long errors5xx, Double ratePct, boolean byStatus) {
    }

    public record Memory(Double pct, Long usedBytes, Long maxBytes, List<TimePoint> series) {
    }

    public record Db(Long active, Long pending, Long timeouts24h, Long threads) {
    }

    public record Ai(Long calls, Long avgMs, Long tokens, Long inputTokens, Long outputTokens, boolean tokenSplit,
                     List<AiDay> daily, int availableDays) {
    }

    public record ServerAi(int period, List<String> failed, int retentionDays, Health health, Latency latency,
                           Errors errors, Memory memory, Db db, Ai ai) {
    }

    public sealed interface ServerAiResponse permits ServerAiOk, ServerAiFailed {
    }

    public record ServerAiOk(boolean ok, ServerAi data, String fetchedAt, boolean cached) implements ServerAiResponse {

        ServerAiOk(ServerAi data, String fetchedAt, boolean cached) {
            this(true, data, fetchedAt, cached);
        }
    }

    /** 서버·AI 실패에는 마지막 성공 값이 없다(trova-admin과 같게). */
    public record ServerAiFailed(boolean ok, ApiError error) implements ServerAiResponse {

        ServerAiFailed(ApiError error) {
            this(false, error);
        }
    }

    public sealed interface GrafanaCheck permits GrafanaCheckOk, CheckFailed {
    }

    public record GrafanaCheckOk(boolean ok, String at) implements GrafanaCheck {

        GrafanaCheckOk(String at) {
            this(true, at);
        }
    }

    /** url: Prometheus 주소(키 아님) */
    public record GrafanaStatus(String keyFile, boolean keyFileFound, boolean configured, String url,
                                List<String> missing, GrafanaCheck check) {
    }
}

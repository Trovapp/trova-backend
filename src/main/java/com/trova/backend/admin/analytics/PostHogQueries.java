package com.trova.backend.admin.analytics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 지표 HogQL을 한 곳에 모은다(trova-admin server/queries.ts를 옮김 — 고칠 때는 두 곳을 같이). 이벤트 이름도 여기서만 정한다.
 * 기간은 7·30·90만 받고, QA distinct_id는 문자열로 이스케이프해서 넣는다.
 */
final class PostHogQueries {

    private PostHogQueries() {
    }

    /** event가 null이면 아직 이름이 정해지지 않아 "수집 전"으로 보인다. */
    record FeatureDef(String key, String name, String hint, String event) {
    }

    record FunnelDef(String key, String label, String event) {
    }

    record SessionBin(String label, int from, Integer to) {
    }

    static final List<FeatureDef> FEATURES = List.of(
            new FeatureDef("video", "영상 분석", "여행 영상 링크를 넣어 장소를 뽑아낸 횟수", "video_analysis_requested"),
            new FeatureDef("plan", "일정 만들기", "뽑은 장소로 날짜별 일정을 만든 횟수", "trip_created"),
            new FeatureDef("save", "장소 저장", "장소를 내 목록에 담은 횟수", "place_saved"),
            new FeatureDef("alt", "대안 찾기", "문 닫은 곳 대신 갈 곳을 찾은 횟수", "alternative_searched"),
            new FeatureDef("share", "공유", "일정 링크를 다른 사람에게 보낸 횟수", "share_link_created"),
            new FeatureDef("voice", "말로 바꾸기", "말로 일정을 고친 횟수", "conversation_started"),
            // 같이 고치기: 앱에 아직 이벤트 이름이 없다. 정해지면 이 줄의 event만 바꾸면 된다.
            new FeatureDef("collab", "같이 고치기", "공유받은 사람이 일정을 함께 고친 횟수", null));

    static final List<FunnelDef> FUNNEL = List.of(
            new FunnelDef("requested", "영상 분석 요청", "video_analysis_requested"),
            new FunnelDef("succeeded", "분석 성공", "video_analysis_succeeded"),
            new FunnelDef("trip", "일정 만들기", "trip_created"),
            new FunnelDef("share", "공유", "share_link_created"));

    static final String SESSION_EVENT = "app_backgrounded";
    static final String SESSION_SECONDS_PROP = "session_seconds";

    /** 세션 길이 구간(초) — 화면 막대 이름과 같은 순서 */
    static final List<SessionBin> SESSION_BINS = List.of(
            new SessionBin("1분 미만", 0, 60),
            new SessionBin("1–3분", 60, 180),
            new SessionBin("3–5분", 180, 300),
            new SessionBin("5–10분", 300, 600),
            new SessionBin("10–20분", 600, 1200),
            new SessionBin("20분 이상", 1200, null));

    /** 코호트 표에 보여 줄 첫 방문 기간(일) */
    static final int COHORT_LOOKBACK_DAYS = 120;

    /** 쿼리 이름 → 화면 묶음. 세션은 두 쿼리 중 하나만 실패해도 묶음 전체를 실패로 본다. */
    static final Map<String, String> QUERY_SECTION = Map.of(
            "overview", "overview",
            "retention", "retention",
            "sessionsBg", "sessions",
            "sessionsId", "sessions",
            "features", "features",
            "funnel", "funnel");

    static String sqlString(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    static void assertPeriod(int p) {
        if (p != 7 && p != 30 && p != 90) {
            throw new IllegalArgumentException("허용하지 않는 기간: " + p);
        }
    }

    /** QA 기기 판별식. 목록이 없으면 항상 거짓 → 모든 이벤트를 실제 사용자로 센다. */
    static String qaExpr(List<String> qaIds) {
        return qaIds.isEmpty() ? "false"
                : "distinct_id IN (" + qaIds.stream().map(PostHogQueries::sqlString).collect(Collectors.joining(", ")) + ")";
    }

    private static String inList(List<String> events) {
        return events.stream().map(PostHogQueries::sqlString).collect(Collectors.joining(", "));
    }

    /** DAU·WAU·이벤트 수·QA 수·첫/마지막 이벤트(최근 90일). DAU 비교값은 지난주 같은 요일의 지금 시각까지. */
    static String overviewQuery(int period, List<String> qaIds) {
        assertPeriod(period);
        return "SELECT\n"
                + "  uniqIf(person_id, toDate(timestamp) = today() AND NOT is_qa) AS dau,\n"
                + "  uniqIf(person_id, toDate(timestamp) = today() - INTERVAL 7 DAY AND timestamp <= now() - INTERVAL 7 DAY AND NOT is_qa) AS dau_prev,\n"
                + "  uniqIf(person_id, timestamp >= now() - INTERVAL 7 DAY AND NOT is_qa) AS wau,\n"
                + "  uniqIf(person_id, timestamp >= now() - INTERVAL 14 DAY AND timestamp < now() - INTERVAL 7 DAY AND NOT is_qa) AS wau_prev,\n"
                + "  countIf(timestamp >= now() - INTERVAL " + period + " DAY AND NOT is_qa) AS real_events,\n"
                + "  countIf(NOT is_qa) AS real_events_90,\n"
                + "  countIf(is_qa) AS qa_events_90,\n"
                + "  uniqIf(distinct_id, is_qa) AS qa_devices,\n"
                + "  count() AS total_90,\n"
                + "  toString(min(timestamp)) AS first_event,\n"
                + "  toString(max(timestamp)) AS last_event,\n"
                + "  toString(today()) AS today\n"
                + "FROM (SELECT person_id, distinct_id, timestamp, " + qaExpr(qaIds)
                + " AS is_qa FROM events WHERE timestamp >= now() - INTERVAL 90 DAY)";
    }

    /**
     * 첫 방문일마다 사람 수, 1·7·30일째 다시 온 수와 그날이 이미 다 지난 사람 수. 안쪽 Date 열(first_day)과 바깥 문자열
     * 결과(d0)의 이름을 다르게 두고, n일째는 addDays로 Date 그대로 만든다(PostHog 400 no_common_type·illegal_type 회피).
     */
    static String retentionQuery(List<String> qaIds) {
        String r1 = ret(1);
        String r7 = ret(7);
        String r30 = ret(30);
        return "SELECT toString(first_day) AS d0, count() AS size, " + r1 + ", " + r7 + ", " + r30 + ", toString(today()) AS today\n"
                + "FROM (\n"
                + "  SELECT person_id, min(toDate(timestamp)) AS first_day, groupUniqArray(toDate(timestamp)) AS days\n"
                + "  FROM events\n"
                + "  WHERE timestamp >= now() - INTERVAL 400 DAY AND NOT (" + qaExpr(qaIds) + ")\n"
                + "  GROUP BY person_id\n"
                + ")\n"
                + "WHERE first_day >= today() - INTERVAL " + COHORT_LOOKBACK_DAYS + " DAY\n"
                + "GROUP BY first_day\n"
                + "ORDER BY first_day\n"
                + "LIMIT 1000";
    }

    private static String ret(int n) {
        String day = "addDays(first_day, " + n + ")";
        return "countIf(" + day + " < today()) AS e" + n + ", countIf(" + day + " < today() AND has(days, " + day + ")) AS r" + n;
    }

    private static String sessionAgg(String inner) {
        String bins = IntStream.range(0, SESSION_BINS.size())
                .mapToObj(i -> {
                    SessionBin b = SESSION_BINS.get(i);
                    return "countIf(secs >= " + b.from() + (b.to() == null ? "" : " AND secs < " + b.to()) + ") AS b" + i;
                })
                .collect(Collectors.joining(",\n  "));
        return "SELECT toString(session_day) AS day, count() AS sessions, sum(secs) AS sum_secs,\n"
                + "  " + bins + "\n"
                + "FROM (" + inner + ")\n"
                + "GROUP BY session_day\n"
                + "ORDER BY session_day\n"
                + "LIMIT 1000";
    }

    /** 세션 비교 구간: 오늘 포함 기간×2일을 하루 단위로(앞 절반은 비교용). */
    private static String sessionFirstDay(int period) {
        return "today() - INTERVAL " + (period * 2 - 1) + " DAY";
    }

    /** 세션 길이 ① app_backgrounded 이벤트의 session_seconds */
    static String sessionsBackgroundedQuery(int period, List<String> qaIds) {
        assertPeriod(period);
        String secs = "toFloat(properties." + SESSION_SECONDS_PROP + ")";
        return sessionAgg("SELECT toDate(timestamp) AS session_day, " + secs + " AS secs\n"
                + "  FROM events\n"
                + "  WHERE event = " + sqlString(SESSION_EVENT) + " AND timestamp >= now() - INTERVAL " + (period * 2) + " DAY\n"
                + "    AND toDate(timestamp) >= " + sessionFirstDay(period) + "\n"
                + "    AND NOT (" + qaExpr(qaIds) + ") AND " + secs + " IS NOT NULL AND " + secs + " >= 0");
    }

    /** 세션 길이 ② $session_id별 첫·마지막 이벤트 사이 시간(이벤트 2개 이상인 세션만). ①이 없을 때 쓴다. */
    static String sessionsByIdQuery(int period, List<String> qaIds) {
        assertPeriod(period);
        return sessionAgg("SELECT toDate(min(timestamp)) AS session_day, dateDiff('second', min(timestamp), max(timestamp)) AS secs\n"
                + "  FROM events\n"
                + "  WHERE timestamp >= now() - INTERVAL " + (period * 2) + " DAY AND NOT (" + qaExpr(qaIds) + ")\n"
                + "    AND coalesce(toString(properties.$session_id), '') != ''\n"
                + "  GROUP BY toString(properties.$session_id)\n"
                + "  HAVING count() >= 2 AND toDate(min(timestamp)) >= " + sessionFirstDay(period));
    }

    /** 기능별 이벤트 횟수·사용자 수(기간 안, 실제/QA 따로) + 최근 1년 수집 여부 */
    static String featuresQuery(int period, List<String> qaIds) {
        assertPeriod(period);
        List<String> events = FEATURES.stream().map(FeatureDef::event).filter(e -> e != null).toList();
        String inP = "timestamp >= now() - INTERVAL " + period + " DAY";
        return "SELECT event,\n"
                + "  countIf(" + inP + " AND NOT is_qa) AS cnt,\n"
                + "  uniqIf(person_id, " + inP + " AND NOT is_qa) AS users,\n"
                + "  countIf(" + inP + " AND is_qa) AS qa_cnt,\n"
                + "  uniqIf(distinct_id, " + inP + " AND is_qa) AS qa_users,\n"
                + "  count() AS ever\n"
                + "FROM (SELECT event, person_id, distinct_id, timestamp, " + qaExpr(qaIds) + " AS is_qa FROM events\n"
                + "  WHERE timestamp >= now() - INTERVAL 365 DAY AND event IN (" + inList(events) + "))\n"
                + "GROUP BY event\n"
                + "LIMIT 100";
    }

    /** 퍼널: 사람마다 windowFunnel로 순서대로 이어진 깊이(level)를 구해 단계별 사람 수. QA 기기가 섞인 사람은 QA로 본다. */
    static String funnelQuery(int period, List<String> qaIds) {
        assertPeriod(period);
        String conds = FUNNEL.stream().map(s -> "event = " + sqlString(s.event())).collect(Collectors.joining(", "));
        String levels = IntStream.range(0, FUNNEL.size())
                .mapToObj(i -> "countIf(level >= " + (i + 1) + ") AS s" + (i + 1))
                .collect(Collectors.joining(",\n  "));
        return "SELECT is_qa,\n"
                + "  " + levels + "\n"
                + "FROM (\n"
                + "  SELECT person_id, max(is_qa) AS is_qa,\n"
                + "    windowFunnel(" + (period * 86400) + ")(toUnixTimestamp(timestamp), " + conds + ") AS level\n"
                + "  FROM (SELECT person_id, event, timestamp, " + qaExpr(qaIds) + " AS is_qa FROM events\n"
                + "    WHERE timestamp >= now() - INTERVAL " + period + " DAY AND event IN ("
                + inList(FUNNEL.stream().map(FunnelDef::event).toList()) + "))\n"
                + "  GROUP BY person_id\n"
                + ")\n"
                + "GROUP BY is_qa\n"
                + "LIMIT 10";
    }

    /** 연결 상태 화면: 최근 1년 동안 실제로 들어온 이벤트 이름 목록 */
    static String eventListQuery() {
        return "SELECT event, count() AS cnt, toString(max(timestamp)) AS last_seen\n"
                + "FROM events\n"
                + "WHERE timestamp >= now() - INTERVAL 365 DAY\n"
                + "GROUP BY event\n"
                + "ORDER BY cnt DESC\n"
                + "LIMIT 200";
    }

    /** 이름 → HogQL(순서 유지) */
    static Map<String, String> dashboardQueries(int period, List<String> qaIds) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("overview", overviewQuery(period, qaIds));
        q.put("retention", retentionQuery(qaIds));
        q.put("sessionsBg", sessionsBackgroundedQuery(period, qaIds));
        q.put("sessionsId", sessionsByIdQuery(period, qaIds));
        q.put("features", featuresQuery(period, qaIds));
        q.put("funnel", funnelQuery(period, qaIds));
        return q;
    }
}

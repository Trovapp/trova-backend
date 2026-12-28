package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsResponses.Bin;
import com.trova.backend.admin.analytics.AnalyticsResponses.CohortRow;
import com.trova.backend.admin.analytics.AnalyticsResponses.D7;
import com.trova.backend.admin.analytics.AnalyticsResponses.DailyValue;
import com.trova.backend.admin.analytics.AnalyticsResponses.Dashboard;
import com.trova.backend.admin.analytics.AnalyticsResponses.Delta;
import com.trova.backend.admin.analytics.AnalyticsResponses.FeatureRow;
import com.trova.backend.admin.analytics.AnalyticsResponses.FunnelStep;
import com.trova.backend.admin.analytics.AnalyticsResponses.Kpi;
import com.trova.backend.admin.analytics.AnalyticsResponses.Links;
import com.trova.backend.admin.analytics.AnalyticsResponses.SessionStats;
import com.trova.backend.admin.analytics.AnalyticsResponses.Totals;
import com.trova.backend.admin.analytics.PostHogQueries.FeatureDef;
import com.trova.backend.admin.analytics.PostHogQueries.FunnelDef;
import com.trova.backend.admin.analytics.PostHogQueries.SessionBin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/** 쿼리 결과(행 목록) → 화면용 숫자(trova-admin server/transform.ts를 옮김). PostHog를 부르지 않는 순수 함수. */
final class DashboardTransform {

    /** 실제 사용자 이벤트가 최근 90일에 이보다 적으면 "데이터 거의 없음" 화면 */
    static final int SPARSE_EVENT_THRESHOLD = 100;

    private DashboardTransform() {
    }

    /** 쿼리 이름별 결과. 실패한 쿼리는 빈 목록 */
    record RawResults(List<Map<String, Object>> overview, List<Map<String, Object>> retention,
                      List<Map<String, Object>> sessionsBg, List<Map<String, Object>> sessionsId,
                      List<Map<String, Object>> features, List<Map<String, Object>> funnel) {

        static RawResults from(Map<String, List<Map<String, Object>>> byName) {
            return new RawResults(get(byName, "overview"), get(byName, "retention"), get(byName, "sessionsBg"),
                    get(byName, "sessionsId"), get(byName, "features"), get(byName, "funnel"));
        }

        private static List<Map<String, Object>> get(Map<String, List<Map<String, Object>>> m, String k) {
            return m.getOrDefault(k, List.of());
        }
    }

    /** JS Number()처럼: 숫자·숫자 문자열·참거짓 → 수, 그 밖은 0 */
    static double num(Object v) {
        double n;
        if (v instanceof Number x) {
            n = x.doubleValue();
        } else if (v instanceof Boolean b) {
            n = b ? 1 : 0;
        } else if (v instanceof String s) {
            try {
                n = s.isBlank() ? 0 : Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                n = Double.NaN;
            }
        } else {
            n = Double.NaN;
        }
        return Double.isFinite(n) ? n : 0;
    }

    private static boolean truthy(Object v) {
        return Boolean.TRUE.equals(v) || (v instanceof Number n && n.doubleValue() == 1) || "1".equals(v) || "true".equals(v);
    }

    static LocalDate parseDay(String s) {
        return LocalDate.parse(s.substring(0, 10));
    }

    /** 월요일 시작 주 */
    static LocalDate mondayOf(LocalDate d) {
        return d.minusDays(d.getDayOfWeek().getValue() - 1L);
    }

    private static String md(String s) {
        LocalDate d = parseDay(s);
        return d.getMonthValue() + "/" + d.getDayOfMonth();
    }

    /** ClickHouse 빈 집계의 min(timestamp)는 1970년 → 없음으로 */
    private static String realTime(Object v) {
        if (!(v instanceof String s) || s.isEmpty() || s.startsWith("1970-01-01")) {
            return null;
        }
        return s;
    }

    private static Long pct(double r, double e) {
        return e > 0 ? Math.round(r / e * 100) : null;
    }

    static int cohortWeeks(int period) {
        return period == 7 ? 2 : period == 30 ? 5 : 13;
    }

    record Retention(List<CohortRow> cohorts, long newWeek, long newWeekPrev, D7 d7) {
    }

    private static final class WeekAcc {
        double size;
        double e1;
        double r1;
        double e7;
        double r7;
        double e30;
        double r30;
    }

    static Retention buildRetention(List<Map<String, Object>> rows, int period, LocalDate today) {
        Map<LocalDate, WeekAcc> byWeek = new HashMap<>();
        LocalDate thisMonday = mondayOf(today);
        double newWeek = 0;
        double newWeekPrev = 0;
        double d7r = 0;
        double d7e = 0;
        LocalDate d7From = today.minusDays(period + 7L);
        for (Map<String, Object> r : rows) {
            if (!(r.get("d0") instanceof String d0s)) {
                continue;
            }
            LocalDate d0 = parseDay(d0s);
            double size = num(r.get("size"));
            WeekAcc acc = byWeek.computeIfAbsent(mondayOf(d0), k -> new WeekAcc());
            acc.size += size;
            acc.e1 += num(r.get("e1"));
            acc.r1 += num(r.get("r1"));
            acc.e7 += num(r.get("e7"));
            acc.r7 += num(r.get("r7"));
            acc.e30 += num(r.get("e30"));
            acc.r30 += num(r.get("r30"));
            if (!d0.isBefore(thisMonday)) {
                newWeek += size;
            }
            // 지난주 같은 기간: 지난 월요일 ~ 7일 전 오늘
            if (!d0.isBefore(thisMonday.minusDays(7)) && !d0.isAfter(today.minusDays(7))) {
                newWeekPrev += size;
            }
            if (!d0.isBefore(d7From)) {
                d7r += num(r.get("r7"));
                d7e += num(r.get("e7"));
            }
        }
        List<CohortRow> cohorts = new ArrayList<>();
        for (int w = cohortWeeks(period) - 1; w >= 0; w--) {
            LocalDate wk = thisMonday.minusDays(7L * w);
            WeekAcc a = byWeek.get(wk);
            if (a == null || a.size == 0) {
                continue;
            }
            cohorts.add(new CohortRow(wk.toString(), Math.round(a.size), pct(a.r1, a.e1), pct(a.r7, a.e7), pct(a.r30, a.e30)));
        }
        Double d7 = d7e > 0 ? Math.round(d7r / d7e * 1000) / 10.0 : null;
        return new Retention(cohorts, Math.round(newWeek), Math.round(newWeekPrev), new D7(d7, Math.round(d7e)));
    }

    static SessionStats buildSessions(List<Map<String, Object>> bg, List<Map<String, Object>> byId, int period,
                                      LocalDate today) {
        String source = total(bg) > 0 ? "app_backgrounded" : total(byId) > 0 ? "session_id" : null;
        List<Map<String, Object>> rows = "app_backgrounded".equals(source) ? bg : "session_id".equals(source) ? byId : List.of();
        // 이번 기간: 오늘 포함 period일, 비교: 그 바로 앞 period일(하루 단위). 범위 밖 날은 버린다.
        LocalDate from = today.minusDays(period - 1L);
        LocalDate prevFrom = from.minusDays(period);
        List<Map<String, Object>> cur = rows.stream()
                .filter(r -> r.get("day") instanceof String s && !parseDay(s).isBefore(from)).toList();
        List<Map<String, Object>> prev = rows.stream()
                .filter(r -> r.get("day") instanceof String s && parseDay(s).isBefore(from) && !parseDay(s).isBefore(prevFrom))
                .toList();
        List<SessionBin> binDefs = PostHogQueries.SESSION_BINS;
        List<Bin> bins = IntStream.range(0, binDefs.size())
                .mapToObj(i -> new Bin(binDefs.get(i).label(),
                        Math.round(cur.stream().mapToDouble(r -> num(r.get("b" + i))).sum())))
                .toList();
        List<DailyValue> daily = cur.stream()
                .filter(r -> num(r.get("sessions")) > 0)
                .map(r -> new DailyValue(md((String) r.get("day")),
                        Math.round(num(r.get("sum_secs")) / num(r.get("sessions")) / 60 * 10) / 10.0))
                .toList();
        return new SessionStats(source != null, source, Math.round(total(cur)), avg(cur), avg(prev), bins, daily);
    }

    private static double total(List<Map<String, Object>> rows) {
        return rows.stream().mapToDouble(r -> num(r.get("sessions"))).sum();
    }

    private static Long avg(List<Map<String, Object>> rows) {
        double n = total(rows);
        return n > 0 ? Math.round(rows.stream().mapToDouble(r -> num(r.get("sum_secs"))).sum() / n) : null;
    }

    static List<FeatureRow> buildFeatures(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> by = new HashMap<>();
        for (Map<String, Object> r : rows) {
            by.put(String.valueOf(r.get("event")), r);
        }
        List<FeatureRow> out = new ArrayList<>();
        for (FeatureDef f : PostHogQueries.FEATURES) {
            Map<String, Object> r = f.event() == null ? Map.of() : by.getOrDefault(f.event(), Map.of());
            out.add(new FeatureRow(f.key(), f.name(), f.hint(), f.event(), Math.round(num(r.get("cnt"))),
                    Math.round(num(r.get("users"))), Math.round(num(r.get("qa_cnt"))), Math.round(num(r.get("qa_users"))),
                    num(r.get("ever")) > 0));
        }
        return out;
    }

    static List<FunnelStep> buildFunnel(List<Map<String, Object>> rows) {
        Map<String, Object> real = first(rows, r -> !truthy(r.get("is_qa")));
        Map<String, Object> qa = first(rows, r -> truthy(r.get("is_qa")));
        List<FunnelStep> out = new ArrayList<>();
        List<FunnelDef> steps = PostHogQueries.FUNNEL;
        for (int i = 0; i < steps.size(); i++) {
            FunnelDef s = steps.get(i);
            String col = "s" + (i + 1);
            out.add(new FunnelStep(s.key(), s.label(), s.event(), Math.round(num(real.get(col))), Math.round(num(qa.get(col)))));
        }
        return out;
    }

    private static Map<String, Object> first(List<Map<String, Object>> rows, Predicate<Map<String, Object>> p) {
        Optional<Map<String, Object>> found = rows.stream().filter(p).findFirst();
        return found.orElse(Map.of());
    }

    static Dashboard buildDashboard(RawResults raw, int period, Instant now, boolean qaConfigured, String eventsLink,
                                    List<String> failed) {
        Map<String, Object> o = raw.overview().isEmpty() ? Map.of() : raw.overview().get(0);
        Object retToday = raw.retention().isEmpty() ? null : raw.retention().get(0).get("today");
        String todayStr;
        if (o.get("today") instanceof String s && !s.isEmpty()) {
            todayStr = s;
        } else if (retToday instanceof String s && !s.isEmpty()) {
            todayStr = s;
        } else {
            todayStr = LocalDate.ofInstant(now, ZoneOffset.UTC).toString();
        }
        LocalDate today = parseDay(todayStr);
        Retention ret = buildRetention(raw.retention(), period, today);
        double realEvents90 = num(o.get("real_events_90"));
        double total90 = num(o.get("total_90"));
        // 개요 조회가 실패하면 이벤트 수를 모르니 "데이터 거의 없음"으로 단정하지 않는다
        String mode = !failed.contains("overview") && realEvents90 < SPARSE_EVENT_THRESHOLD ? "sparse" : "normal";
        Kpi kpi = new Kpi(
                new Delta(Math.round(num(o.get("dau"))), Math.round(num(o.get("dau_prev")))),
                new Delta(Math.round(num(o.get("wau"))), Math.round(num(o.get("wau_prev")))),
                ret.d7(),
                new Delta(ret.newWeek(), ret.newWeekPrev()));
        Totals totals = new Totals(
                Math.round(num(o.get("real_events"))),
                Math.round(realEvents90),
                Math.round(num(o.get("qa_events_90"))),
                Math.round(num(o.get("qa_devices"))),
                total90 > 0 ? realTime(o.get("first_event")) : null,
                total90 > 0 ? realTime(o.get("last_event")) : null);
        return new Dashboard(period, List.copyOf(failed), today.toString(), mode, kpi, ret.cohorts(),
                buildFeatures(raw.features()), buildFunnel(raw.funnel()),
                buildSessions(raw.sessionsBg(), raw.sessionsId(), period, today), totals, qaConfigured,
                new Links(eventsLink));
    }
}

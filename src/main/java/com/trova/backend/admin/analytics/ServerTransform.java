package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsResponses.Ai;
import com.trova.backend.admin.analytics.AnalyticsResponses.AiDay;
import com.trova.backend.admin.analytics.AnalyticsResponses.Db;
import com.trova.backend.admin.analytics.AnalyticsResponses.Errors;
import com.trova.backend.admin.analytics.AnalyticsResponses.Health;
import com.trova.backend.admin.analytics.AnalyticsResponses.Latency;
import com.trova.backend.admin.analytics.AnalyticsResponses.Memory;
import com.trova.backend.admin.analytics.AnalyticsResponses.ServerAi;
import com.trova.backend.admin.analytics.AnalyticsResponses.TimePoint;
import com.trova.backend.admin.analytics.PromClient.Point;
import com.trova.backend.admin.analytics.PromClient.Series;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Prometheus 응답 → 서버·AI 화면 값(trova-admin server/serverTransform.ts를 옮김). 빈 결과·NaN은 null(데이터 없음). */
final class ServerTransform {

    private ServerTransform() {
    }

    /** 첫 시계열의 마지막 값(없으면 null) */
    static Double scalar(List<Series> s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        List<Point> pts = s.get(0).points();
        for (int i = pts.size() - 1; i >= 0; i--) {
            if (pts.get(i).v() != null) {
                return pts.get(i).v();
            }
        }
        return null;
    }

    private static ZonedDateTime kst(double sec) {
        return Instant.ofEpochMilli((long) ((sec + PromQueries.KST_OFFSET) * 1000)).atZone(ZoneOffset.UTC);
    }

    /** 한국 시간 HH:mm */
    static String kstClock(double sec) {
        ZonedDateTime d = kst(sec);
        return String.format("%02d:%02d", d.getHour(), d.getMinute());
    }

    /** 한국 시간 M/D */
    static String kstDate(double sec) {
        ZonedDateTime d = kst(sec);
        return d.getMonthValue() + "/" + d.getDayOfMonth();
    }

    /** 첫 시계열 → 그래프 점(NaN·Inf는 건너뜀) */
    static List<TimePoint> toPoints(List<Series> s, double scale, int digits) {
        double f = Math.pow(10, digits);
        if (s == null || s.isEmpty()) {
            return List.of();
        }
        return s.get(0).points().stream()
                .filter(p -> p.v() != null)
                .map(p -> new TimePoint(kstClock(p.t()), Math.round(p.v() * scale * f) / f))
                .toList();
    }

    record Downs(long downs, long minutes) {
    }

    /** 다운 횟수: 성공(≠0) → 실패(0)로 바뀐 횟수. 처음부터 실패면 1번. 빈 점은 건너뜀 */
    static Downs countDowns(List<Series> s) {
        List<Point> pts = s == null || s.isEmpty() ? List.of()
                : s.get(0).points().stream().filter(p -> p.v() != null).toList();
        if (pts.isEmpty()) {
            return null;
        }
        long downs = 0;
        long minutes = 0;
        Double prev = null;
        for (Point p : pts) {
            if (p.v() == 0) {
                minutes++;
                if (prev == null || prev != 0) {
                    downs++;
                }
            }
            prev = p.v();
        }
        return new Downs(downs, minutes);
    }

    /** 응답 코드별 요청 수 → 전체·5xx·비율. status 라벨이 없으면 합계만 */
    static Errors errorStats(List<Series> s) {
        record Row(String status, double v) {
        }
        List<Row> rows = new ArrayList<>();
        for (Series x : s == null ? List.<Series>of() : s) {
            Double v = scalar(List.of(x));
            if (v != null) {
                rows.add(new Row(x.metric().get(PromQueries.LABEL_STATUS), v));
            }
        }
        if (rows.isEmpty()) {
            return new Errors(null, null, null, false);
        }
        double total = rows.stream().mapToDouble(Row::v).sum();
        boolean byStatus = rows.stream().anyMatch(r -> r.status() != null && !r.status().isEmpty());
        if (!byStatus) {
            return new Errors(Math.round(total), null, null, false);
        }
        double e = rows.stream().filter(r -> r.status() != null && r.status().matches("^5\\d\\d$")).mapToDouble(Row::v).sum();
        return new Errors(Math.round(total), Math.round(e), total > 0 ? Math.round(e / total * 1000) / 10.0 : null, true);
    }

    private enum TokenKind { INPUT, OUTPUT, TOTAL, OTHER }

    private static TokenKind tokenKind(Map<String, String> metric) {
        String v = metric.getOrDefault(PromQueries.LABEL_TOKEN_TYPE, "");
        v = v == null ? "" : v.toLowerCase();
        if (PromQueries.TOKEN_INPUT.contains(v)) {
            return TokenKind.INPUT;
        }
        if (PromQueries.TOKEN_OUTPUT.contains(v)) {
            return TokenKind.OUTPUT;
        }
        return "total".equals(v) ? TokenKind.TOTAL : TokenKind.OTHER;
    }

    private static final class DayAcc {
        double calls;
        double input;
        double output;
        double other;
        double total;

        void add(TokenKind kind, double v) {
            switch (kind) {
                case INPUT -> input += v;
                case OUTPUT -> output += v;
                case TOTAL -> total += v;
                case OTHER -> other += v;
            }
        }
    }

    record AiDaily(List<AiDay> daily, int availableDays, Long calls, Long tokens, Long inputTokens, Long outputTokens,
                   boolean tokenSplit) {
    }

    /** 한 시간 단위 점을 한국 시간 날짜별로 더해 기간의 날마다 한 칸을 만든다. 보존 기간 밖 날은 값 없이 */
    static AiDaily aiDaily(int period, long nowSec, List<Series> calls, List<Series> tokens) {
        int availableDays = PromQueries.aiWindow(period, nowSec).availableDays();
        long today = PromQueries.kstDayStart(nowSec);
        Map<Long, DayAcc> acc = new HashMap<>();
        // 점 t는 (t-1h, t] 동안의 증가량 → 시작 시각의 날짜로
        Function<Double, DayAcc> get = t -> acc.computeIfAbsent(PromQueries.kstDayStart(t - 3600), k -> new DayAcc());
        boolean callsSeen = false;
        for (Series s : calls == null ? List.<Series>of() : calls) {
            for (Point p : s.points()) {
                if (p.v() != null) {
                    get.apply(p.t()).calls += p.v();
                    callsSeen = true;
                }
            }
        }
        boolean split = false;
        boolean tokensSeen = false;
        for (Series s : tokens == null ? List.<Series>of() : tokens) {
            TokenKind kind = tokenKind(s.metric());
            if (kind == TokenKind.INPUT || kind == TokenKind.OUTPUT) {
                split = true;
            }
            for (Point p : s.points()) {
                if (p.v() != null) {
                    get.apply(p.t()).add(kind, p.v());
                    tokensSeen = true;
                }
            }
        }
        List<AiDay> daily = new ArrayList<>();
        for (int i = period - 1; i >= 0; i--) {
            long k = today - i * PromQueries.DAY;
            boolean out = i >= availableDays;
            DayAcc a = acc.get(k);
            // 입력·출력이 있으면 그 합(total 라벨은 중복이라 버림), 없으면 total 또는 라벨 없는 합계
            double dayTokens = a == null ? 0 : split ? a.input + a.output + a.other : a.total + a.other;
            daily.add(new AiDay(
                    kstDate(k),
                    out,
                    out || !callsSeen ? null : Math.round(a == null ? 0 : a.calls),
                    out || !tokensSeen ? null : Math.round(dayTokens),
                    out || !split ? null : Math.round(a == null ? 0 : a.input),
                    out || !split ? null : Math.round(a == null ? 0 : a.output)));
        }
        return new AiDaily(daily, availableDays, sum(daily, AiDay::calls), sum(daily, AiDay::tokens),
                split ? sum(daily, AiDay::inputTokens) : null, split ? sum(daily, AiDay::outputTokens) : null, split);
    }

    private static Long sum(List<AiDay> daily, Function<AiDay, Long> f) {
        List<Long> v = daily.stream().filter(d -> !d.outOfRetention()).map(f).toList();
        if (v.stream().allMatch(x -> x == null)) {
            return null;
        }
        return v.stream().mapToLong(x -> x == null ? 0 : x).sum();
    }

    /** 사용률은 0~100% 안으로(겹친 시계열 등으로 넘치는 값 방지) */
    private static double clampPct(double v) {
        return Math.min(100, Math.max(0, v));
    }

    private static Long round(Double v) {
        return v == null ? null : Math.round(v);
    }

    static ServerAi buildServerAi(Map<String, List<Series>> raw, int period, Instant now, List<String> failed) {
        long nowSec = Math.floorDiv(now.toEpochMilli(), 1000);
        Double up = scalar(raw.get("healthNow"));
        Downs downs = countDowns(raw.get("healthRange"));
        Double cert = scalar(raw.get("certExpiry"));
        Double probe = scalar(raw.get("probeMs"));
        Double used = scalar(raw.get("memUsed"));
        Double max = scalar(raw.get("memMax"));
        List<TimePoint> memSeries = toPoints(raw.get("memPctRange"), 1, 1).stream()
                .map(p -> new TimePoint(p.label(), clampPct(p.value())))
                .toList();
        Double pctNow = scalar(raw.get("memPct"));
        Double pct = pctNow != null ? Double.valueOf(clampPct(Math.round(pctNow * 10) / 10.0))
                : memSeries.isEmpty() ? null : Double.valueOf(memSeries.get(memSeries.size() - 1).value());
        Double p95 = scalar(raw.get("p95Day"));
        AiDaily ai = aiDaily(period, nowSec, raw.get("aiCalls"), raw.get("aiTokens"));
        Double avg = scalar(raw.get("aiAvg"));
        return new ServerAi(
                period,
                List.copyOf(failed),
                PromQueries.RETENTION_DAYS,
                new Health(
                        up == null ? null : up > 0,
                        downs == null ? null : downs.downs(),
                        downs == null ? null : downs.minutes(),
                        cert == null ? null : (long) Math.floor((cert - nowSec) / PromQueries.DAY),
                        probe == null ? null : Math.round(probe * 1000)),
                new Latency(p95 == null ? null : Math.round(p95 * 1000), toPoints(raw.get("p95Range"), 1000, 0)),
                errorStats(raw.get("reqByStatus")),
                new Memory(pct, round(used), round(max), memSeries),
                new Db(round(scalar(raw.get("dbActive"))), round(scalar(raw.get("dbPending"))),
                        round(scalar(raw.get("dbTimeouts"))), round(scalar(raw.get("threads")))),
                new Ai(ai.calls(), avg == null ? null : Math.round(avg * 1000), ai.tokens(), ai.inputTokens(),
                        ai.outputTokens(), ai.tokenSplit(), ai.daily(), ai.availableDays()));
    }
}

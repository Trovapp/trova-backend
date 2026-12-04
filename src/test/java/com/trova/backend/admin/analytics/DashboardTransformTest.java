package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsResponses.Bin;
import com.trova.backend.admin.analytics.AnalyticsResponses.CohortRow;
import com.trova.backend.admin.analytics.AnalyticsResponses.D7;
import com.trova.backend.admin.analytics.AnalyticsResponses.DailyValue;
import com.trova.backend.admin.analytics.AnalyticsResponses.Dashboard;
import com.trova.backend.admin.analytics.AnalyticsResponses.Delta;
import com.trova.backend.admin.analytics.AnalyticsResponses.SessionStats;
import com.trova.backend.admin.analytics.DashboardTransform.RawResults;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.trova.backend.admin.analytics.AnalyticsFakes.DASH_NOW;
import static com.trova.backend.admin.analytics.AnalyticsFakes.row;
import static com.trova.backend.admin.analytics.AnalyticsFakes.table;
import static org.assertj.core.api.Assertions.assertThat;

/** trova-admin server/transform.test.ts와 같은 입력 → 같은 출력. 응답 전체 JSON은 trova-admin 계약과 한 글자씩 맞춘 파일과 비교한다. */
class DashboardTransformTest {

    private static final String LINK = "https://eu.posthog.com/project/1/activity/explore";
    private static final RawResults EMPTY = new RawResults(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    private static final LocalDate TODAY = LocalDate.parse("2026-12-01");

    private static List<Map<String, Object>> rows(String tableJson) {
        return PostHogClient.toRows(AnalyticsFakes.JSON.readValue(tableJson, Object.class));
    }

    private static Dashboard build(RawResults raw, int period) {
        return DashboardTransform.buildDashboard(raw, period, DASH_NOW, false, LINK, List.of());
    }

    @Test
    void 결과가_완전히_비어도_깨지지_않고_데이터_거의_없음_세션_수집_전() {
        Dashboard d = build(EMPTY, 30);
        assertThat(d.mode()).isEqualTo("sparse");
        assertThat(d.today()).isEqualTo("2026-12-01");
        assertThat(d.kpi().dau()).isEqualTo(new Delta(0, 0));
        assertThat(d.kpi().d7()).isEqualTo(new D7(null, 0));
        assertThat(d.sessions().collected()).isFalse();
        assertThat(d.sessions().avgSeconds()).isNull();
        assertThat(d.cohorts()).isEmpty();
        assertThat(d.features()).hasSize(7).allSatisfy(f -> {
            assertThat(f.count()).isZero();
            assertThat(f.collected()).isFalse();
        });
        assertThat(d.funnel()).extracting(AnalyticsResponses.FunnelStep::value).containsExactly(0L, 0L, 0L, 0L);
        assertThat(d.totals().firstEvent()).isNull();
    }

    @Test
    void 데이터가_거의_없으면_sparse_40건_세션_없음() {
        Map<String, List<Map<String, Object>>> byName = new LinkedHashMap<>();
        AnalyticsFakes.sparseTables().forEach((k, v) -> byName.put(k, rows(v)));
        Dashboard d = build(RawResults.from(byName), 30);
        assertThat(d.mode()).isEqualTo("sparse");
        assertThat(d.totals().realEvents90()).isEqualTo(40);
        assertThat(d.totals().firstEvent()).isEqualTo("2026-11-26 09:00:00");
        assertThat(d.sessions().collected()).isFalse();
        assertThat(d.features().get(0)).satisfies(v -> {
            assertThat(v.key()).isEqualTo("video");
            assertThat(v.count()).isEqualTo(12);
            assertThat(v.users()).isEqualTo(4);
            assertThat(v.collected()).isTrue();
        });
        assertThat(d.features().get(6).event()).isNull();
        assertThat(d.features().get(6).collected()).isFalse();
        assertThat(d.funnel()).extracting(AnalyticsResponses.FunnelStep::value).containsExactly(4L, 4L, 4L, 2L);
        // 11/26 첫 방문 4명: 1일째 지났지만 아무도 안 옴 → 0%, 7일째는 아직
        assertThat(d.cohorts()).containsExactly(new CohortRow("2026-11-23", 4, 0L, null, null));
    }

    @Test
    void ClickHouse_빈_집계의_1970년_시각은_없음으로() {
        RawResults raw = new RawResults(List.of(row("total_90", 0, "first_event", "1970-01-01 00:00:00")), List.of(), List.of(),
                List.of(), List.of(), List.of());
        assertThat(build(raw, 7).totals().firstEvent()).isNull();
    }

    @Test
    void 이벤트가_충분하면_normal이고_QA는_퍼널에서_따로() {
        RawResults raw = new RawResults(List.of(row("real_events_90", 5000, "total_90", 5000)), List.of(), List.of(), List.of(),
                List.of(), List.of(row("is_qa", true, "s1", 2, "s2", 1, "s3", 0, "s4", 0),
                row("is_qa", false, "s1", 100, "s2", 80, "s3", 50, "s4", 10)));
        Dashboard d = build(raw, 30);
        assertThat(d.mode()).isEqualTo("normal");
        assertThat(d.funnel()).extracting(s -> List.of(s.value(), s.qa()))
                .containsExactly(List.of(100L, 2L), List.of(80L, 1L), List.of(50L, 0L), List.of(10L, 0L));
    }

    @Test
    void 재방문은_주_월요일_단위로_묶고_7일_재방문율과_이번_주_새_사용자를_센다() {
        DashboardTransform.Retention r = DashboardTransform.buildRetention(List.of(
                row("d0", "2026-11-10", "size", 10, "e1", 10, "r1", 5, "e7", 10, "r7", 3, "e30", 0, "r30", 0),
                row("d0", "2026-11-12", "size", 10, "e1", 10, "r1", 4, "e7", 10, "r7", 1, "e30", 0, "r30", 0),
                row("d0", "2026-11-30", "size", 4, "e1", 4, "r1", 1, "e7", 0, "r7", 0, "e30", 0, "r30", 0),
                row("d0", "2026-12-01", "size", 2, "e1", 0, "r1", 0, "e7", 0, "r7", 0, "e30", 0, "r30", 0)), 30, TODAY);
        assertThat(DashboardTransform.mondayOf(LocalDate.parse("2026-11-12"))).isEqualTo(LocalDate.parse("2026-11-09"));
        assertThat(r.cohorts().get(0)).isEqualTo(new CohortRow("2026-11-09", 20, 45L, 20L, null));
        assertThat(r.cohorts().get(r.cohorts().size() - 1)).isEqualTo(new CohortRow("2026-11-30", 6, 25L, null, null));
        assertThat(r.newWeek()).isEqualTo(6);
        assertThat(r.d7()).isEqualTo(new D7(20.0, 20));
    }

    private static Map<String, Object> day(String d, int sessions, int sum) {
        return row("day", d, "sessions", sessions, "sum_secs", sum, "b0", 0, "b1", 0, "b2", sessions, "b3", 0, "b4", 0, "b5", 0);
    }

    @Test
    void 세션은_app_backgrounded가_있으면_그걸_쓰고_기간_앞_절반은_비교값() {
        SessionStats s = DashboardTransform.buildSessions(rows(table(day("2026-11-20", 2, 600), day("2026-11-30", 4, 960),
                day("2026-12-01", 2, 480))), List.of(), 7, TODAY);
        assertThat(s.source()).isEqualTo("app_backgrounded");
        assertThat(s.count()).isEqualTo(6);
        assertThat(s.avgSeconds()).isEqualTo(240);
        assertThat(s.prevAvgSeconds()).isEqualTo(300);
        assertThat(s.daily()).containsExactly(new DailyValue("11/30", 4), new DailyValue("12/1", 4));
        assertThat(s.bins()).contains(new Bin("3–5분", 6));
    }

    @Test
    void 세션_비교_구간은_그_전_기간과_같은_일수이고_더_앞선_날은_버린다() {
        SessionStats s = DashboardTransform.buildSessions(rows(table(day("2026-11-17", 10, 99999), day("2026-11-18", 2, 600),
                day("2026-12-01", 2, 480))), List.of(), 7, TODAY);
        assertThat(s.prevAvgSeconds()).isEqualTo(300);
        assertThat(s.count()).isEqualTo(2);
    }

    @Test
    void 세션이_없으면_session_id_간격_둘_다_없으면_수집_전() {
        assertThat(DashboardTransform.buildSessions(List.of(), List.of(day("2026-12-01", 1, 60)), 7, TODAY).source())
                .isEqualTo("session_id");
        SessionStats none = DashboardTransform.buildSessions(List.of(), List.of(), 7, TODAY);
        assertThat(none.collected()).isFalse();
        assertThat(none.source()).isNull();
        assertThat(none.count()).isZero();
        assertThat(none.daily()).isEmpty();
    }

    @Test
    void 응답_JSON_전체가_trova_admin_계약과_같다() throws IOException {
        AnalyticsFakes.FakeHttp http = new AnalyticsFakes.FakeHttp(AnalyticsFakes.posthog(AnalyticsFakes.sparseTables(), Map.of()));
        PostHogDashboardService svc = new PostHogDashboardService(() -> new AnalyticsKeys.PostHogOk(AnalyticsFakes.POSTHOG), http,
                new AnalyticsFakes.MutableClock(DASH_NOW), Duration.ofSeconds(10), Duration.ofSeconds(30), line -> { });
        JsonNode actual = AnalyticsFakes.JSON.readTree(AnalyticsFakes.json(svc.getDashboard(30, false)));
        JsonNode expected;
        try (InputStream in = getClass().getResourceAsStream("/admin-analytics/dashboard-sparse-30.json")) {
            expected = AnalyticsFakes.JSON.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void 실패_응답은_ok_false_error_lastGood_null이고_빈_status_missing은_필드가_없다() {
        JsonNode n = AnalyticsFakes.JSON.readTree(AnalyticsFakes.json(
                new AnalyticsResponses.DashboardFailed(AnalyticsResponses.ApiError.of("network"), null)));
        assertThat(n.toString()).isEqualTo("{\"ok\":false,\"error\":{\"kind\":\"network\"},\"lastGood\":null}");
    }
}

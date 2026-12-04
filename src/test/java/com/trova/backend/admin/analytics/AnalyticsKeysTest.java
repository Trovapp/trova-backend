package com.trova.backend.admin.analytics;

import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaIncomplete;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaMissing;
import com.trova.backend.admin.analytics.AnalyticsKeys.GrafanaOk;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogIncomplete;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogMissing;
import com.trova.backend.admin.analytics.AnalyticsKeys.PostHogOk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_GRAFANA_TOKEN;
import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_KEY;
import static com.trova.backend.admin.analytics.AnalyticsFakes.FAKE_PROM_URL;
import static org.assertj.core.api.Assertions.assertThat;

class AnalyticsKeysTest {

    private static AnalyticsKeys keys(String phKey, String project, String host, String qa, String url, String user, String token) {
        return new AnalyticsKeys(phKey, project, host, qa, url, user, token, 10000);
    }

    @Test
    void 키가_하나도_없으면_둘_다_missing이고_지울_값도_없다() {
        AnalyticsKeys k = keys("", "", "", "", "", "", "");
        assertThat(k.posthog()).isInstanceOf(PostHogMissing.class);
        assertThat(k.grafana()).isInstanceOf(GrafanaMissing.class);
        assertThat(k.secrets()).isEmpty();
    }

    @Test
    void PostHog는_호스트를_비우면_EU_기본값이고_QA_목록은_형식이_맞는_것만() {
        AnalyticsKeys k = keys(" " + FAKE_KEY + " ", "369460", "", "qa-1, bad id ,qa_2", "", "", "");
        PostHogOk ok = (PostHogOk) k.posthog();
        assertThat(ok.config().host()).isEqualTo("https://eu.posthog.com");
        assertThat(ok.config().apiKey()).isEqualTo(FAKE_KEY);
        assertThat(ok.config().qaIds()).containsExactly("qa-1", "qa_2");
        assertThat(ok.toString()).doesNotContain(FAKE_KEY);
        assertThat(AnalyticsKeys.normalizeHost("https://us.posthog.com/")).isEqualTo("https://us.posthog.com");
    }

    @Test
    void PostHog_값이_빠지거나_https가_아니면_incomplete와_빠진_이름() {
        assertThat(keys("", "369460", "", "", "", "", "").posthog())
                .isEqualTo(new PostHogIncomplete(List.of("POSTHOG_QUERY_API_KEY"), "https://eu.posthog.com", "369460"));
        assertThat(keys(FAKE_KEY, "abc", "http://evil.example", "", "", "", "").posthog())
                .isEqualTo(new PostHogIncomplete(List.of("POSTHOG_PROJECT_ID", "POSTHOG_HOST"), null, null));
    }

    @Test
    void Grafana는_https만_받고_끝의_슬래시를_지운다() {
        AnalyticsKeys k = keys("", "", "", "", FAKE_PROM_URL + "/", "3746326", FAKE_GRAFANA_TOKEN);
        assertThat(((GrafanaOk) k.grafana()).config().url()).isEqualTo(FAKE_PROM_URL);
        assertThat(k.grafana().toString()).doesNotContain(FAKE_GRAFANA_TOKEN);
        assertThat(keys("", "", "", "", "http://evil.example/api/prom", "abc", "").grafana())
                .isEqualTo(new GrafanaIncomplete(List.of("GRAFANA_PROM_URL", "GRAFANA_PROM_USER", "GRAFANA_PROM_TOKEN"), null));
        assertThat(AnalyticsKeys.normalizePromUrl("https://u:p@x.grafana.net/api/prom")).isNull();
        assertThat(AnalyticsKeys.normalizePromUrl("https://x.grafana.net/api/prom?a=1")).isNull();
    }

    @Test
    void 지울_값에는_PostHog_키_Grafana_토큰_Basic_머리_값이_모두_들어간다() {
        AnalyticsKeys k = keys(FAKE_KEY, "369460", "", "", FAKE_PROM_URL, "3746326", FAKE_GRAFANA_TOKEN);
        String basic = AnalyticsKeys.basicAuth("3746326", FAKE_GRAFANA_TOKEN);
        assertThat(k.secrets()).containsExactly(FAKE_KEY, FAKE_GRAFANA_TOKEN, basic);
        String leaked = "a " + FAKE_KEY + " b " + basic + " c " + FAKE_GRAFANA_TOKEN;
        assertThat(AnalyticsKeys.redact(leaked, k.secrets())).isEqualTo("a [숨김] b [숨김] c [숨김]");
        // 너무 짧은 값은 지우지 않는다(일반 글자를 망가뜨리지 않게)
        assertThat(AnalyticsKeys.redact("abc abc", List.of("abc"))).isEqualTo("abc abc");
    }
}

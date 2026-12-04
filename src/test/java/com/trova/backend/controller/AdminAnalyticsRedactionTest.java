package com.trova.backend.controller;

import com.trova.backend.admin.analytics.AnalyticsHttp;
import com.trova.backend.admin.analytics.AnalyticsKeys;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.AdminWebAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 키가 있는 서버에서 외부 응답에 키·토큰이 섞여 와도 관리자 응답 본문에는 [숨김]만 남는다(#609, 이중 안전장치).
 * 실제 외부 호출은 가짜 HTTP로 바꾼다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties = {
        "app.admin.users=google:redact-admin",
        "app.admin-analytics.posthog.api-key=" + AdminAnalyticsRedactionTest.KEY,
        "app.admin-analytics.posthog.project-id=369460",
        "app.admin-analytics.grafana.prom-url=https://prometheus-test.grafana.net/api/prom",
        "app.admin-analytics.grafana.prom-user=3746326",
        "app.admin-analytics.grafana.prom-token=" + AdminAnalyticsRedactionTest.TOKEN,
})
class AdminAnalyticsRedactionTest {

    static final String KEY = "phx_TEST_SECRET_KEY_123456";
    static final String TOKEN = "glc_TEST_GRAFANA_TOKEN_abcdef123456";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private AnalyticsHttp http;

    @Test
    void 외부_응답에_키와_토큰이_섞여_와도_응답에서_지운다() throws Exception {
        String basic = AnalyticsKeys.basicAuth("3746326", TOKEN);
        String leaked = KEY + "|" + TOKEN + "|" + basic;
        String events = "{\"columns\":[\"event\",\"cnt\",\"last_seen\"],\"results\":[[\"" + leaked + "\",1,\"" + leaked + "\"]]}";
        when(http.send(startsWith("https://eu.posthog.com/api/projects/369460/query/"),
                argThat(h -> ("Bearer " + KEY).equals(h.get("Authorization"))), any()))
                .thenReturn(CompletableFuture.completedFuture(new AnalyticsHttp.Result(200, events)));
        String promError = "{\"status\":\"error\",\"errorType\":\"bad_data\",\"error\":\"" + leaked + "\"}";
        when(http.send(startsWith("https://prometheus-test.grafana.net/api/prom/"), anyMap(), isNull()))
                .thenReturn(CompletableFuture.completedFuture(new AnalyticsHttp.Result(401, promError)));

        String status = body("/api/admin/analytics/status?refresh=1");
        assertThat(status).doesNotContain(KEY).doesNotContain(TOKEN).doesNotContain(basic).contains("[숨김]|[숨김]|[숨김]");
        assertThat(status).contains("\"configured\":true").contains("\"projectId\":\"369460\"");

        String serverStatus = body("/api/admin/analytics/server/status?refresh=1");
        assertThat(serverStatus).doesNotContain(TOKEN).doesNotContain(basic)
                .contains("\"error\":{\"kind\":\"unauthorized\",\"status\":401}");

        String server = body("/api/admin/analytics/server?period=7");
        assertThat(server).isEqualTo("{\"ok\":false,\"error\":{\"kind\":\"unauthorized\",\"status\":401}}");

        String dashboard = body("/api/admin/analytics/dashboard?period=30");
        assertThat(dashboard).doesNotContain(KEY).doesNotContain(TOKEN).doesNotContain(basic);
    }

    private String body(String url) throws Exception {
        return mockMvc.perform(get(url).with(AdminWebAuth.adminWebToken(jwtService, userRepository, "redact-admin")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}

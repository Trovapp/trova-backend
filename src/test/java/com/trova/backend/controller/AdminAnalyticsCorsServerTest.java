package com.trova.backend.controller;

import com.trova.backend.admin.analytics.PostHogDashboardService;
import com.trova.backend.entity.User;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.RateLimitWindow;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/**
 * 관리자 웹이 받는 오류 응답에도 CORS 머리가 붙는지 실제 서버(Tomcat)로 확인한다(#611).
 * 머리가 빠지면 브라우저가 응답을 버리고 fetch를 거절해, 화면이 401·403·429·500을 "운영 서버에 닿지 못했어요"로 보인다.
 * 403·429·500은 /error로 다시 넘겨 만들어지므로 MockMvc로는 이 경로를 볼 수 없다.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.admin.users=google:cors-admin-a,google:cors-admin-b",
                "app.admin-web-url=https://trova-admin.example.dev",
                "app.admin.rate-limit.admin-api-per-minute=2"})
class AdminAnalyticsCorsServerTest {

    private static final String ADMIN_WEB = "https://trova-admin.example.dev";
    private static final String DASHBOARD = "/api/admin/analytics/dashboard?period=30";

    @LocalServerPort private int port;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository userRepository;
    @MockitoBean private PostHogDashboardService dashboardService;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> get(String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + DASHBOARD))
                .header("Origin", ADMIN_WEB);
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return client.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String adminWebToken(String sub) {
        User user = userRepository.findByProviderAndProviderUserId("google", sub)
                .orElseGet(() -> userRepository.save(new User("google", sub, sub, null)));
        return jwtService.issueAdminWeb(user);
    }

    private static void assertCors(HttpResponse<String> r, int status) {
        assertThat(r.statusCode()).isEqualTo(status);
        assertThat(r.headers().firstValue("Access-Control-Allow-Origin")).contains(ADMIN_WEB);
    }

    @Test
    void 토큰_없이_부르면_401에도_CORS_머리가_있다() throws Exception {
        assertCors(get(null), 401);
    }

    @Test
    void 잘못된_토큰도_401에_CORS_머리가_있다() throws Exception {
        assertCors(get("not-a-jwt"), 401);
    }

    @Test
    void 관리자가_아니면_403에도_CORS_머리가_있다() throws Exception {
        assertCors(get(adminWebToken("cors-not-admin")), 403);
    }

    @Test
    void 처리_중_예외로_500이어도_CORS_머리가_있다() throws Exception {
        when(dashboardService.getDashboard(anyInt(), anyBoolean())).thenThrow(new IllegalStateException("boom"));
        assertCors(get(adminWebToken("cors-admin-a")), 500);
    }

    @Test
    void 관리자_분당_한도를_넘긴_429에도_CORS_머리가_있다() throws Exception {
        RateLimitWindow.awaitFreshMinute();
        String token = adminWebToken("cors-admin-b");
        get(token);
        get(token);
        assertCors(get(token), 429);
    }
}

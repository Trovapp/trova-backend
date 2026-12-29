package com.trova.backend.limits;

import com.trova.backend.entity.User;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.RateLimitWindow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * API 동시 처리 상한(ADR 0070)이 실제 서버의 필터 순서에서 IP 한도·CORS 뒤, 인증 앞에 서는지 본다(PR #621 검수 M2·M3).
 * 단위 테스트는 필터만 직접 불러 순서가 바뀌어도 통과하므로 Tomcat까지 띄운다.
 * 자리 하나(상한 1, 대기 0)는 테스트용 경로가 latch로 붙잡는다. IP는 Tomcat이 X-Forwarded-For를 반영한 값이라(127.0.0.1은 믿는 프록시)
 * 요청마다 문서용 주소(198.51.100.0/24)를 따로 준다.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // 테스트용 application.yml이 본 설정을 대체하므로 운영과 같게 X-Forwarded-For를 읽게 한다.
                "server.forward-headers-strategy=native",
                "app.admission.max-concurrent=1",
                "app.admission.max-queue=0",
                "app.admission.max-wait-ms=100",
                "app.rate-limit.ip-per-minute=1",
                "app.web-app-url=https://trova-web.example.dev"})
class ApiAdmissionOrderServerTest {

    private static final String WEB_APP = "https://trova-web.example.dev";
    private static final String HOLD = "/api/_admission-test/hold";
    private static final AtomicReference<CountDownLatch> ENTERED = new AtomicReference<>();
    private static final AtomicReference<CountDownLatch> RELEASE = new AtomicReference<>();
    private static final AtomicInteger NEXT_IP = new AtomicInteger(1);

    @TestConfiguration
    static class HoldRoute {
        @Bean
        RouterFunction<ServerResponse> admissionHoldRoute() {
            return RouterFunctions.route().GET(HOLD, request -> {
                ENTERED.get().countDown();
                RELEASE.get().await(10, TimeUnit.SECONDS);
                return ServerResponse.ok().body("held");
            }).build();
        }
    }

    @LocalServerPort private int port;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository userRepository;

    private final HttpClient client = HttpClient.newHttpClient();
    private CompletableFuture<HttpResponse<String>> held;

    private static String nextIp() {
        return "198.51.100." + NEXT_IP.getAndIncrement();
    }

    private HttpRequest.Builder request(String path, String ip) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-For", ip)
                .header("Origin", WEB_APP);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @BeforeEach
    void holdTheOnlySlot() throws Exception {
        RateLimitWindow.awaitFreshMinute();
        ENTERED.set(new CountDownLatch(1));
        RELEASE.set(new CountDownLatch(1));
        User user = userRepository.findByProviderAndProviderUserId("google", "admission-order")
                .orElseGet(() -> userRepository.save(new User("google", "admission-order", "admission-order", null)));
        HttpRequest hold = request(HOLD, nextIp())
                .header("Authorization", "Bearer " + jwtService.issue(user)).GET().build();
        held = client.sendAsync(hold, HttpResponse.BodyHandlers.ofString());
        assertThat(ENTERED.get().await(10, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach
    void releaseSlot() throws Exception {
        RELEASE.get().countDown();
        assertThat(held.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void 자리가_없어_503이어도_웹이_CORS로_본문과_Retry_After를_읽을_수_있다() throws Exception {
        HttpResponse<String> r = send(request("/api/places", nextIp()).GET().build());

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.headers().firstValue("Access-Control-Allow-Origin")).contains(WEB_APP);
        assertThat(r.headers().firstValue("Access-Control-Expose-Headers").orElse("")).contains("Retry-After");
        // 기본 설정은 5~10초 정수 중 무작위(#703, ADR 0070).
        assertThat(Integer.parseInt(r.headers().firstValue("Retry-After").orElseThrow())).isBetween(5, 10);
        assertThat(r.body()).contains("\"code\":\"SERVER_BUSY\"");
    }

    @Test
    void 인증보다_먼저_거절해_토큰_없는_요청도_401이_아니라_503이다() throws Exception {
        HttpResponse<String> r = send(request("/api/trips", nextIp()).GET().build());

        assertThat(r.statusCode()).isEqualTo(503);
    }

    @Test
    void 사전_요청은_자리가_없어도_CORS가_답한다() throws Exception {
        HttpResponse<String> r = send(request("/api/places", nextIp())
                .header("Access-Control-Request-Method", "GET")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Access-Control-Allow-Origin")).contains(WEB_APP);
    }

    @Test
    void IP_한도를_넘은_요청은_대기_줄에_서지_않고_429를_받는다() throws Exception {
        String ip = nextIp();
        // 분당 1회 — 첫 요청은 IP 한도를 지나 입장에서 503, 둘째는 입장까지 가지 않고 429.
        assertThat(send(request("/api/places", ip).GET().build()).statusCode()).isEqualTo(503);

        HttpResponse<String> r = send(request("/api/places", ip).GET().build());

        assertThat(r.statusCode()).isEqualTo(429);
    }
}

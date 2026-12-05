package com.trova.backend.limits;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * API 동시 처리 상한(#619, ADR 0070). 설정을 바꾼 Spring 컨텍스트를 새로 띄우지 않고 필터만 직접 부른다(IpRateLimitFilterTest와 같은 이유).
 * 자리를 잡고 있는 요청은 다른 스레드에서 latch로 붙잡아 둔다.
 */
class ApiAdmissionFilterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        pool.shutdownNow();
    }

    private ApiAdmissionFilter filter(int maxConcurrent, long maxWaitMs, int maxQueue) {
        return new ApiAdmissionFilter(true, maxConcurrent, maxWaitMs, maxQueue, 5, registry);
    }

    private static MockHttpServletRequest get(String uri) {
        return new MockHttpServletRequest("GET", uri);
    }

    private MockHttpServletResponse call(ApiAdmissionFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    /** 자리 하나를 다른 스레드에서 잡고 release가 풀릴 때까지 놓지 않는다. */
    private Future<MockHttpServletResponse> holdSlot(ApiAdmissionFilter filter) throws Exception {
        FilterChain blocking = (req, res) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Future<MockHttpServletResponse> held = pool.submit(() -> {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(get("/api/trips/1"), response, blocking);
            return response;
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        return held;
    }

    private double rejected(String reason) {
        return registry.counter("trova.admission.rejected", "reason", reason).count();
    }

    @Test
    void 상한_안이면_그대로_처리한다() throws Exception {
        ApiAdmissionFilter filter = filter(2, 100, 10);

        MockHttpServletResponse response = call(filter, get("/api/places"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(registry.get("trova.admission.active").gauge().value()).isZero();
    }

    @Test
    void 자리가_차면_기다렸다가_자리가_나면_처리한다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 5_000, 10);
        Future<MockHttpServletResponse> held = holdSlot(filter);

        Future<MockHttpServletResponse> waiting = pool.submit(() -> call(filter, get("/api/places")));
        Thread.sleep(200);
        assertThat(waiting.isDone()).isFalse();
        assertThat(registry.get("trova.admission.waiting").gauge().value()).isEqualTo(1.0);
        release.countDown();

        assertThat(waiting.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(held.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(rejected("wait_timeout") + rejected("queue_full")).isZero();
    }

    @Test
    void 기다림이_상한을_넘으면_503과_Retry_After로_거절한다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 150, 10);
        holdSlot(filter);

        MockHttpServletResponse response = call(filter, get("/api/places"));

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("5");
        assertThat(response.getContentAsString()).contains("\"code\":\"SERVER_BUSY\"");
        assertThat(rejected("wait_timeout")).isEqualTo(1.0);
        assertThat(registry.get("trova.admission.waiting").gauge().value()).isZero();
    }

    @Test
    void 기다리는_요청이_상한을_넘으면_기다리지_않고_바로_거절한다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 5_000, 0);
        holdSlot(filter);

        long start = System.nanoTime();
        MockHttpServletResponse response = call(filter, get("/api/places"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(elapsedMs).isLessThan(1_000);
        assertThat(rejected("queue_full")).isEqualTo(1.0);
    }

    @Test
    void 처리_중_예외가_나도_자리를_돌려준다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 100, 10);
        FilterChain failing = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(get("/api/places"), new MockHttpServletResponse(), failing))
                .isInstanceOf(IllegalStateException.class);

        assertThat(call(filter, get("/api/places")).getStatus()).isEqualTo(200);
        assertThat(registry.get("trova.admission.active").gauge().value()).isZero();
    }

    @Test
    void SSE와_사진과_API_밖_경로는_묶지_않는다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 50, 0);
        holdSlot(filter);

        assertThat(call(filter, get("/api/trips/1/events")).getStatus()).isEqualTo(200);
        assertThat(call(filter, new MockHttpServletRequest("POST", "/api/conversations/s1/messages/stream")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/places/3/photos")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/trip-places/3/photos")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/saved-places/3/photos")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/actuator/health")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/places")).getStatus()).isEqualTo(503);
    }

    @Test
    void 외부_API를_기다리는_경로는_묶지_않는다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 50, 0);
        holdSlot(filter);

        assertThat(call(filter, new MockHttpServletRequest("POST", "/api/conversations/s1/messages")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/places/3/details")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/trip-places/3/details")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/saved-places/3/details")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/places/search")).getStatus()).isEqualTo(200);
        assertThat(call(filter, new MockHttpServletRequest("POST", "/api/recommendations")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/trip-places/3/alternatives")).getStatus()).isEqualTo(200);
        assertThat(call(filter, new MockHttpServletRequest("POST", "/api/trips/1/days/2/weather-check")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api/admin/analytics/dashboard")).getStatus()).isEqualTo(200);
    }

    @Test
    void 사전_요청_OPTIONS는_자리를_쓰지_않는다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 50, 0);
        holdSlot(filter);

        assertThat(call(filter, new MockHttpServletRequest("OPTIONS", "/api/places")).getStatus()).isEqualTo(200);
    }

    @Test
    void 비슷하지만_다른_경로와_메서드는_묶는다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 50, 0);
        holdSlot(filter);

        // 홈·여행 화면 경로는 묶는다 — 빈 시간 추천은 여행 열기마다 불리고 측정(6단계)에 들어 있었다.
        assertThat(call(filter, get("/api/trips/1/days/1/gap-recommendations")).getStatus()).isEqualTo(503);
        // 사진·상세라도 메서드가 다르거나 경로가 정확히 맞지 않으면 묶는다(검수 L3).
        assertThat(call(filter, new MockHttpServletRequest("POST", "/api/places/3/photos")).getStatus()).isEqualTo(503);
        assertThat(call(filter, get("/api/places/3/extra/photos")).getStatus()).isEqualTo(503);
        assertThat(call(filter, new MockHttpServletRequest("PATCH", "/api/trip-places/3/details")).getStatus()).isEqualTo(503);
        assertThat(call(filter, get("/api/conversations/s1/messages")).getStatus()).isEqualTo(503);
        // 관리자 API는 분석 대리 조회만 뺀다.
        assertThat(call(filter, get("/api/admin/users")).getStatus()).isEqualTo(503);
        assertThat(call(filter, get("/api/admin/analytics")).getStatus()).isEqualTo(503);
        // /api/ 접두어가 아니면 묶지 않는다.
        assertThat(call(filter, get("/apix/places")).getStatus()).isEqualTo(200);
        assertThat(call(filter, get("/api")).getStatus()).isEqualTo(200);
    }

    @Test
    void 동시_상한_N개까지는_바로_처리하고_N_더하기_1번째는_기다린다() throws Exception {
        ApiAdmissionFilter filter = filter(2, 5_000, 10);
        CountDownLatch twoEntered = new CountDownLatch(2);
        FilterChain blocking = (req, res) -> {
            twoEntered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                filter.doFilter(get("/api/trips/1"), new MockHttpServletResponse(), blocking);
                return null;
            });
        }
        assertThat(twoEntered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(registry.get("trova.admission.active").gauge().value()).isEqualTo(2.0);

        Future<MockHttpServletResponse> third = pool.submit(() -> call(filter, get("/api/places")));
        Thread.sleep(200);
        assertThat(third.isDone()).isFalse();
        assertThat(registry.get("trova.admission.waiting").gauge().value()).isEqualTo(1.0);
        release.countDown();
        assertThat(third.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
    }

    @Test
    void 대기_상한_Q개까지는_기다리고_Q_더하기_1번째는_바로_거절한다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 5_000, 1);
        holdSlot(filter);

        Future<MockHttpServletResponse> first = pool.submit(() -> call(filter, get("/api/places")));
        Thread.sleep(200);
        assertThat(first.isDone()).isFalse();

        MockHttpServletResponse second = call(filter, get("/api/places"));
        assertThat(second.getStatus()).isEqualTo(503);
        assertThat(rejected("queue_full")).isEqualTo(1.0);

        release.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
    }

    @Test
    void 기다리다_인터럽트되면_503이고_대기_초과와_나눠_센다() throws Exception {
        ApiAdmissionFilter filter = filter(1, 5_000, 10);
        holdSlot(filter);
        MockHttpServletResponse response = new MockHttpServletResponse();
        Thread waiter = new Thread(() -> {
            try {
                filter.doFilter(get("/api/places"), response, new MockFilterChain());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        waiter.start();
        Thread.sleep(200);
        assertThat(registry.get("trova.admission.waiting").gauge().value()).isEqualTo(1.0);

        waiter.interrupt();
        waiter.join(5_000);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(rejected("interrupted")).isEqualTo(1.0);
        assertThat(rejected("wait_timeout")).isZero();
        assertThat(registry.get("trova.admission.waiting").gauge().value()).isZero();
    }

    @Test
    void 끄면_묶지_않는다() throws Exception {
        ApiAdmissionFilter off = new ApiAdmissionFilter(false, 1, 50, 0, 5, registry);
        FilterChain blocking = (req, res) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        pool.submit(() -> {
            off.doFilter(get("/api/trips/1"), new MockHttpServletResponse(), blocking);
            return null;
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(call(off, get("/api/places")).getStatus()).isEqualTo(200);
        assertThat(registry.get("trova.admission.enabled").gauge().value()).isZero();
    }

    @Test
    void 켜져_있으면_enabled_지표가_1이다() {
        filter(1, 50, 0);

        assertThat(registry.get("trova.admission.enabled").gauge().value()).isEqualTo(1.0);
    }
}

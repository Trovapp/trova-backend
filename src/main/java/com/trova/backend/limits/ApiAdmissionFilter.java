package com.trova.backend.limits;

import com.trova.backend.controller.ApiErrors;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;

/**
 * API 요청 동시 처리 상한(#619, ADR 0070). 0.125 CPU 복제에서 100명이 한꺼번에 홈을 열면 Tomcat 스레드 200개가 800건을 모두 받아
 * DB 연결 10개 앞에 100개 넘게 줄을 서고(30초 연결 시간 초과 → 500), 처리 중 객체로 힙이 비지 않아 Full GC가 연달아 돌며,
 * CPU를 모두 나눠 써 거의 모든 요청이 함께 30초를 넘겼다.
 * 그래서 /api/** 는 동시에 max-concurrent개만 처리하고(기본 8 — DB 연결 10보다 작게 두어 뒤 작업 몫을 남김),
 * 나머지는 먼저 온 순서로 max-wait-ms까지 기다린다. 기다리는 요청이 max-queue를 넘거나 기다림이 끝나면 503 + Retry-After.
 * 묶지 않는 것(UNLIMITED): /api 밖, OPTIONS, SSE(연결을 오래 잡음), 장소 사진(ADR 0066의 별도 상한·503),
 * 요청 스레드에서 외부 API(Gemini·구글·날씨·PostHog)를 수 초~20초 기다리는 경로 — 이런 요청 8개가 자리를 모두 붙잡으면
 * 홈·목록까지 줄을 서므로 뺀다(PR #621 검수 M1). 단일 JVM 범위.
 * 빈 시간 추천은 공용 자리 중 최대 몇 개(칸)만 쓴다(T92, ADR 0075). 칸을 먼저 잡고 공용 자리를 잡으므로 서버 전체 동시 처리는
 * 공용 자리 수 그대로다. 칸이 차면 같은 503 + Retry-After.
 * Retry-After는 retry-after-seconds부터 retry-after-jitter-seconds만큼 넓힌 정수 초 중 무작위다(#703, ADR 0070). 같은 순간 거절된
 * 앱들이 모두 같은 초 뒤에 다시 몰려 또 거절되지 않게 흩는다. 폭이 0이면 예전처럼 retry-after-seconds 고정.
 * 순서: Spring Security 체인 안 CorsFilter 바로 뒤(SecurityConfig.addFilterAfter). IP 한도(IpRateLimitFilter)는 체인보다 앞이라
 * 한 IP가 대기 줄을 채우지 못하고, 503에도 CORS 머리가 붙으며, 사전 요청(OPTIONS)은 CorsFilter가 답해 여기까지 오지 않는다.
 * 인증 필터보다는 앞이라 거절에 드는 일은 여전히 작다. 서블릿 필터 자동 등록은 SecurityConfig에서 끈다(두 번 돌지 않게).
 */
@Component
public class ApiAdmissionFilter extends OncePerRequestFilter {

    /** 응답 본문의 code. 의도한 거절이라 오류 로그는 WARN이 아니라 INFO(ApiErrors). */
    public static final String CODE = "SERVER_BUSY";
    static final String MESSAGE = "지금 사용자가 많아 잠시 처리하지 못했어요. 잠시 후 다시 시도해 주세요.";

    /** 상한에 묶지 않는 /api 경로(메서드 + 컨텍스트 경로를 뺀 경로 전체 일치). 새 경로를 빼려면 여기와 ADR 0070 4항을 함께 고친다. */
    static final List<Route> UNLIMITED = List.of(
            // SSE — 연결을 오래 잡는다.
            new Route("GET", "/api/trips/[^/]+/events"),
            new Route("POST", "/api/conversations/[^/]+/messages/stream"),
            // 장소 사진 — ADR 0066의 HeavyWorkLimiter 상한·503이 따로 있다(이중 제한 방지).
            new Route("GET", "/api/(places|trip-places|saved-places)/[^/]+/photos"),
            // 외부 API를 요청 스레드에서 기다린다(검수 M1). 사용자 하루 한도(DailyQuotaService)·관리자 분당 한도가 따로 있다.
            new Route("POST", "/api/conversations/[^/]+/messages"),
            new Route("GET", "/api/(places|trip-places|saved-places)/[^/]+/details"),
            new Route("GET", "/api/places/search"),
            new Route("POST", "/api/recommendations"),
            new Route("GET", "/api/trip-places/[^/]+/alternatives"),
            new Route("POST", "/api/trips/[^/]+/days/[^/]+/weather-check"),
            new Route("GET", "/api/admin/analytics/.+"));

    /**
     * 빈 시간 추천(T92, ADR 0075). 켜면 공용 자리 중 최대 몇 개(HeavyWorkLimiter lane "gap")만 쓴다. Google 근처 검색을 기다리는
     * 요청이 공용 자리를 모두 잡아 여행 상세·공유 링크·북마크가 그 뒤에 줄 서지 않게 한다. 끄면 예전처럼 공용 자리만 쓴다.
     */
    static final Route GAP_RECOMMENDATIONS = new Route("GET", "/api/trips/[^/]+/days/[^/]+/gap-recommendations");
    static final String GAP_LANE = "gap";

    record Route(String method, Pattern path) {
        Route(String method, String regex) {
            this(method, Pattern.compile(regex));
        }

        boolean matches(String requestMethod, String requestPath) {
            return method.equals(requestMethod) && path.matcher(requestPath).matches();
        }
    }

    private final boolean enabled;
    private final int maxConcurrent;
    private final long maxWaitMs;
    private final int maxQueue;
    private final int retryAfterSeconds;
    private final int retryAfterJitterSeconds;
    private final IntUnaryOperator randomBelow;
    private final Semaphore slots;
    private final AtomicInteger waiting = new AtomicInteger();
    private final Counter rejectedQueueFull;
    private final Counter rejectedWaitTimeout;
    private final Counter rejectedInterrupted;
    private final HeavyWorkLimiter gapLane;

    /** 빈 시간 추천 전용 칸 없이(예전과 같음). */
    public ApiAdmissionFilter(boolean enabled, int maxConcurrent, long maxWaitMs, int maxQueue, int retryAfterSeconds,
                              MeterRegistry registry) {
        this(enabled, maxConcurrent, maxWaitMs, maxQueue, retryAfterSeconds, false, 1, 0, registry);
    }

    /** Retry-After를 흩지 않고(폭 0) 고정 값으로. */
    public ApiAdmissionFilter(boolean enabled, int maxConcurrent, long maxWaitMs, int maxQueue, int retryAfterSeconds,
                              boolean gapLaneEnabled, int gapLaneMaxConcurrent, long gapLaneWaitMs, MeterRegistry registry) {
        this(enabled, maxConcurrent, maxWaitMs, maxQueue, retryAfterSeconds, 0, gapLaneEnabled, gapLaneMaxConcurrent,
                gapLaneWaitMs, registry);
    }

    @Autowired
    public ApiAdmissionFilter(
            @Value("${app.admission.enabled:true}") boolean enabled,
            @Value("${app.admission.max-concurrent:8}") int maxConcurrent,
            @Value("${app.admission.max-wait-ms:10000}") long maxWaitMs,
            @Value("${app.admission.max-queue:100}") int maxQueue,
            @Value("${app.admission.retry-after-seconds:5}") int retryAfterSeconds,
            @Value("${app.admission.retry-after-jitter-seconds:5}") int retryAfterJitterSeconds,
            @Value("${app.gap-recommendations.lane.enabled:true}") boolean gapLaneEnabled,
            @Value("${app.gap-recommendations.lane.max-concurrent:3}") int gapLaneMaxConcurrent,
            @Value("${app.gap-recommendations.lane.wait-ms:1000}") long gapLaneWaitMs,
            MeterRegistry registry
    ) {
        this(enabled, maxConcurrent, maxWaitMs, maxQueue, retryAfterSeconds, retryAfterJitterSeconds, gapLaneEnabled,
                gapLaneMaxConcurrent, gapLaneWaitMs, registry, bound -> ThreadLocalRandom.current().nextInt(bound));
    }

    /** randomBelow: 1 이상인 bound를 받아 0 이상 bound 미만 정수를 준다. 테스트는 정해진 값을 넣는다. */
    ApiAdmissionFilter(boolean enabled, int maxConcurrent, long maxWaitMs, int maxQueue, int retryAfterSeconds,
                       int retryAfterJitterSeconds, boolean gapLaneEnabled, int gapLaneMaxConcurrent, long gapLaneWaitMs,
                       MeterRegistry registry, IntUnaryOperator randomBelow) {
        this.enabled = enabled;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        // 빈 시간 추천 칸(T92, ADR 0075). 공용 자리 안에서 나눈 몫이라 공용 자리보다 하나 적게까지만 둔다(다른 요청 몫을 남김).
        // 지표는 trova.heavy.*{lane=gap}. 거절은 공용 자리와 같은 503 + Retry-After.
        this.gapLane = enabled && gapLaneEnabled
                ? new HeavyWorkLimiter(GAP_LANE, gapLaneLimit(gapLaneMaxConcurrent, this.maxConcurrent),
                        Duration.ofMillis(Math.max(0, gapLaneWaitMs)), Math.max(1, retryAfterSeconds), registry)
                : null;
        this.maxWaitMs = Math.max(0, maxWaitMs);
        this.maxQueue = Math.max(0, maxQueue);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.retryAfterJitterSeconds = Math.max(0, retryAfterJitterSeconds);
        this.randomBelow = randomBelow;
        // 공정: 먼저 기다린 요청이 먼저 자리를 받는다(새로 온 요청이 끼어들지 않음).
        this.slots = new Semaphore(this.maxConcurrent, true);
        // 꺼져 있어도 max 등은 나오므로, 대시보드가 켜짐 여부를 따로 보게 한다(검수 L5).
        Gauge.builder("trova.admission.enabled", () -> this.enabled ? 1 : 0)
                .description("1 if the API admission limit is on").register(registry);
        Gauge.builder("trova.admission.active", slots, s -> this.maxConcurrent - s.availablePermits())
                .description("API requests holding an admission slot").register(registry);
        Gauge.builder("trova.admission.max", () -> this.maxConcurrent)
                .description("API admission slot limit").register(registry);
        Gauge.builder("trova.admission.waiting", waiting, AtomicInteger::get)
                .description("API requests waiting for an admission slot").register(registry);
        this.rejectedQueueFull = rejected(registry, "queue_full");
        this.rejectedWaitTimeout = rejected(registry, "wait_timeout");
        this.rejectedInterrupted = rejected(registry, "interrupted");
    }

    /** 빈 시간 추천 칸 크기: 1 이상, 공용 자리가 둘 이상이면 공용 자리 - 1 이하. */
    static int gapLaneLimit(int requested, int maxConcurrent) {
        int upper = maxConcurrent > 1 ? maxConcurrent - 1 : 1;
        return Math.min(Math.max(1, requested), upper);
    }

    private static Counter rejected(MeterRegistry registry, String reason) {
        return Counter.builder("trova.admission.rejected").tag("reason", reason)
                .description("API requests rejected with 503 because no admission slot was free").register(registry);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled) {
            return true;
        }
        String path = pathOf(request);
        String method = request.getMethod();
        if (!path.startsWith("/api/") || "OPTIONS".equals(method)) {
            return true;
        }
        for (Route route : UNLIMITED) {
            if (route.matches(method, path)) {
                return true;
            }
        }
        return false;
    }

    private static String pathOf(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HeavyWorkLimiter.Permit gapPermit = null;
        if (gapLane != null && GAP_RECOMMENDATIONS.matches(request.getMethod(), pathOf(request))) {
            // 빈 시간 추천은 칸(공용 자리 중 최대 몇 개)을 먼저 잡고, 그다음 다른 요청과 같이 공용 자리를 잡는다(T92 수정 1).
            // 그래서 서버 전체 동시 처리는 공용 자리 수를 넘지 않고, 빈 시간 추천이 자리를 모두 차지하지도 못한다.
            gapPermit = gapLane.tryAcquire();
            if (gapPermit == null) {
                // 칸이 가득. 같은 과부하 응답(503 + Retry-After, SERVER_BUSY)으로 거절한다.
                reject(response);
                return;
            }
        }
        try (HeavyWorkLimiter.Permit ignored = gapPermit) {
            admit(request, response, chain);
        }
    }

    private void admit(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!acquire(response)) {
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            // 비동기 응답이면 비동기를 시작한 뒤 여기로 돌아오므로 그때 자리를 돌려준다.
            slots.release();
        }
    }

    /** 자리를 잡으면 true. 못 잡으면 503을 쓰고 false. */
    private boolean acquire(HttpServletResponse response) throws IOException {
        try {
            // 공정 세마포어에서 시간 인수가 있는 tryAcquire는 앞에 기다리는 요청이 있으면 끼어들지 않는다.
            if (slots.tryAcquire(0, TimeUnit.MILLISECONDS)) {
                return true;
            }
            if (waiting.incrementAndGet() > maxQueue) {
                waiting.decrementAndGet();
                rejectedQueueFull.increment();
                reject(response);
                return false;
            }
            boolean acquired;
            try {
                acquired = slots.tryAcquire(maxWaitMs, TimeUnit.MILLISECONDS);
            } finally {
                waiting.decrementAndGet();
            }
            if (acquired) {
                return true;
            }
            rejectedWaitTimeout.increment();
        } catch (InterruptedException e) {
            // 서버가 닫히며 요청 스레드를 끊은 경우 — 10초 대기 초과와 나눠 센다(검수 L1).
            Thread.currentThread().interrupt();
            rejectedInterrupted.increment();
        }
        reject(response);
        return false;
    }

    /** 이번 거절의 Retry-After 초: retry-after-seconds 이상 retry-after-seconds + 폭 이하 정수. 앱은 정수 초만 읽는다. */
    int nextRetryAfterSeconds() {
        if (retryAfterJitterSeconds == 0) {
            return retryAfterSeconds;
        }
        return retryAfterSeconds + randomBelow.applyAsInt(retryAfterJitterSeconds + 1);
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", String.valueOf(nextRetryAfterSeconds()));
        ApiErrors.write(response, 503, Map.of("code", CODE, "message", MESSAGE));
    }
}

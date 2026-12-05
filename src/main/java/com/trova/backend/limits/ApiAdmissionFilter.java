package com.trova.backend.limits;

import com.trova.backend.controller.ApiErrors;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * API 요청 동시 처리 상한(#619, ADR 0070). 0.125 CPU 복제에서 100명이 한꺼번에 홈을 열면 Tomcat 스레드 200개가 800건을 모두 받아
 * DB 연결 10개 앞에 100개 넘게 줄을 서고(30초 연결 시간 초과 → 500), 처리 중 객체로 힙이 비지 않아 Full GC가 연달아 돌며,
 * CPU를 모두 나눠 써 거의 모든 요청이 함께 30초를 넘겼다.
 * 그래서 /api/** 는 동시에 max-concurrent개만 처리하고(기본 8 — DB 연결 10보다 작게 두어 뒤 작업 몫을 남김),
 * 나머지는 먼저 온 순서로 max-wait-ms까지 기다린다. 기다리는 요청이 max-queue를 넘거나 기다림이 끝나면 503 + Retry-After.
 * 묶지 않는 것: /api 밖, SSE(여행 변경 GET …/events, 대화 POST …/messages/stream — 연결을 오래 잡음),
 * 장소 사진(…/photos — ADR 0066의 별도 상한·503). 단일 JVM 범위. Spring Security·인증보다 먼저 돌아 거절에 드는 일을 줄인다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ApiAdmissionFilter extends OncePerRequestFilter {

    /** 응답 본문의 code. 의도한 거절이라 오류 로그는 WARN이 아니라 INFO(ApiErrors). */
    public static final String CODE = "SERVER_BUSY";
    static final String MESSAGE = "지금 사용자가 많아 잠시 처리하지 못했어요. 잠시 후 다시 시도해 주세요.";

    private final boolean enabled;
    private final int maxConcurrent;
    private final long maxWaitMs;
    private final int maxQueue;
    private final String retryAfter;
    private final Semaphore slots;
    private final AtomicInteger waiting = new AtomicInteger();
    private final Counter rejectedQueueFull;
    private final Counter rejectedWaitTimeout;

    public ApiAdmissionFilter(
            @Value("${app.admission.enabled:true}") boolean enabled,
            @Value("${app.admission.max-concurrent:8}") int maxConcurrent,
            @Value("${app.admission.max-wait-ms:10000}") long maxWaitMs,
            @Value("${app.admission.max-queue:100}") int maxQueue,
            @Value("${app.admission.retry-after-seconds:5}") int retryAfterSeconds,
            MeterRegistry registry
    ) {
        this.enabled = enabled;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.maxWaitMs = Math.max(0, maxWaitMs);
        this.maxQueue = Math.max(0, maxQueue);
        this.retryAfter = String.valueOf(Math.max(1, retryAfterSeconds));
        // 공정: 먼저 기다린 요청이 먼저 자리를 받는다(새로 온 요청이 끼어들지 않음).
        this.slots = new Semaphore(this.maxConcurrent, true);
        Gauge.builder("trova.admission.active", slots, s -> this.maxConcurrent - s.availablePermits())
                .description("API requests holding an admission slot").register(registry);
        Gauge.builder("trova.admission.max", () -> this.maxConcurrent)
                .description("API admission slot limit").register(registry);
        Gauge.builder("trova.admission.waiting", waiting, AtomicInteger::get)
                .description("API requests waiting for an admission slot").register(registry);
        this.rejectedQueueFull = rejected(registry, "queue_full");
        this.rejectedWaitTimeout = rejected(registry, "wait_timeout");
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
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith("/api/") || path.endsWith("/photos")) {
            return true;
        }
        String method = request.getMethod();
        return ("GET".equals(method) && path.endsWith("/events"))
                || ("POST".equals(method) && path.endsWith("/messages/stream"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        rejectedWaitTimeout.increment();
        reject(response);
        return false;
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", retryAfter);
        ApiErrors.write(response, 503, Map.of("code", CODE, "message", MESSAGE));
    }
}

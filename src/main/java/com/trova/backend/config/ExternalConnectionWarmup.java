package com.trova.backend.config;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Google Places·카카오 로컬 연결을 서버 시작 직후 미리 맺고, 쉬는 동안에도 끊기지 않게 유지한다(T85).
 *
 * - 재시작 직후 첫 Google 호출이 520ms(운영)였다 — DNS·TCP·TLS·클래스 적재가 사용자 요청에 얹혔다.
 * - 연결 풀(PooledHttpClient)은 쉬는 연결을 jdk.httpclient.keepalive.timeout(서버 main에서 90초)까지 두고, Google은 쉬는 연결을
 *   120~240초, 카카오는 60~120초 뒤 닫는다(측정: docs/monitoring/2026-12-12-external-connection-reuse). 운영 호출 간격은 이보다 길 때가
 *   많아 keepalive-interval(기본 45초)마다 같은 요청을 다시 보내 연결을 살려 둔다. 0이면 시작할 때 한 번만 맺는다.
 * - 보내는 요청은 키·인증 헤더 없이 기본 주소(/)에 GET 하나 — 두 곳 모두 404로 끝나 과금·호출 한도·api_call_logs에 잡히지 않는다.
 * - 별도 데몬 스레드에서 돌려 시작을 늦추지 않고, 실패해도 로그만 남긴다.
 */
@Component
public class ExternalConnectionWarmup {

    private static final Logger log = LoggerFactory.getLogger(ExternalConnectionWarmup.class);

    private final List<WarmableConnection> connections;
    private final boolean enabled;
    private final Duration keepAliveInterval;
    private ScheduledExecutorService scheduler;

    @Autowired
    public ExternalConnectionWarmup(ObjectProvider<WarmableConnection> connections,
                                    @Value("${app.external-warmup.enabled:true}") boolean enabled,
                                    @Value("${app.external-warmup.keepalive-interval:45s}") Duration keepAliveInterval) {
        this(connections.orderedStream().toList(), enabled, keepAliveInterval);
    }

    ExternalConnectionWarmup(List<WarmableConnection> connections, boolean enabled, Duration keepAliveInterval) {
        this.connections = connections;
        this.enabled = enabled;
        this.keepAliveInterval = keepAliveInterval;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled || connections.isEmpty()) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "external-warmup");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.execute(this::warmUpAll);
        if (!keepAliveInterval.isZero() && !keepAliveInterval.isNegative()) {
            long millis = keepAliveInterval.toMillis();
            scheduler.scheduleWithFixedDelay(this::keepAlive, millis, millis, TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 모든 연결을 한 번씩 맺고 걸린 시간을 남긴다. 테스트에서 직접 부른다. */
    List<Result> warmUpAll() {
        List<Result> results = new ArrayList<>();
        for (WarmableConnection connection : connections) {
            Result result = warmUp(connection);
            results.add(result);
            if (result.status() > 0) {
                log.info("외부 연결 예열: {} status={} {}ms", result.name(), result.status(), result.millis());
            }
        }
        return results;
    }

    private void keepAlive() {
        for (WarmableConnection connection : connections) {
            Result result = warmUp(connection);
            if (result.status() > 0) {
                log.debug("외부 연결 유지: {} status={} {}ms", result.name(), result.status(), result.millis());
            }
        }
    }

    private Result warmUp(WarmableConnection connection) {
        long start = System.nanoTime();
        int status;
        try {
            status = connection.warmUpConnection();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = -1;
        } catch (Exception e) {
            status = -1;
            log.warn("외부 연결 예열 실패: {} {}", connection.connectionName(), e.getClass().getSimpleName());
        }
        return new Result(connection.connectionName(), status, (System.nanoTime() - start) / 1_000_000);
    }

    record Result(String name, int status, long millis) {
    }
}

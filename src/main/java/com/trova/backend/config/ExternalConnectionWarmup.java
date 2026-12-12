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
 * Google Places·카카오 로컬 연결을 서버 시작 직후 미리 맺고, 쉬는 동안에도 끊기지 않게 유지한다(T85, ADR 0072).
 *
 * - 재시작 직후 첫 Google 호출이 520ms(운영)였다 — DNS·TCP·TLS·클래스 적재가 사용자 요청에 얹혔다.
 * - 연결 풀(PooledHttpClient)은 쉬는 연결을 JDK 기본 유지 시간(jdk.httpclient.keepalive.timeout, JDK 21 기본 30초)까지만 둔다.
 *   이 값은 JVM 전체 설정이라 바꾸지 않는다(웹 푸시·이미지 등 다른 JDK HttpClient 사용처에도 걸리므로).
 *   대신 keepalive-interval(기본 24초 = 30초의 80%)마다 같은 요청을 보내 연결이 30초 쉬는 일이 없게 한다.
 *   Google은 쉬는 연결을 120~240초, 카카오는 60~120초 뒤 닫으므로(측정: docs/monitoring/2026-12-12-external-connection-reuse) 24초면 양쪽 모두 안쪽이다.
 * - 보내는 요청은 키·인증 헤더 없이 기본 주소(/)에 GET 하나 — 두 곳 모두 404로 끝나 과금·호출 한도·api_call_logs에 잡히지 않는다.
 * - 운영(app.instance-name=prod)에서만 기본으로 켠다. 로컬·테스트에서 외부로 요청을 보내지 않게. app.external-warmup.enabled로 직접 켜고 끈다.
 * - 별도 데몬 스레드에서 돌려 시작을 늦추지 않고, 어떤 예외·Error가 나도 경고 한 줄만 남기고 다음 주기를 계속한다.
 */
@Component
public class ExternalConnectionWarmup {

    private static final Logger log = LoggerFactory.getLogger(ExternalConnectionWarmup.class);

    /** JDK HttpClient가 쉬는 연결을 두는 시간의 JDK 21 기본값(jdk.httpclient.keepalive.timeout 미설정 시). */
    static final Duration JDK_DEFAULT_KEEPALIVE = Duration.ofSeconds(30);
    /** 기본 유지 주기 — JDK 기본 유지 시간의 80%. */
    static final String DEFAULT_INTERVAL_TEXT = "24s";
    static final Duration DEFAULT_INTERVAL = Duration.parse("PT" + DEFAULT_INTERVAL_TEXT);
    static final String KEEPALIVE_PROPERTY = "jdk.httpclient.keepalive.timeout";

    private final List<WarmableConnection> connections;
    private final boolean enabled;
    private final Duration keepAliveInterval;
    private ScheduledExecutorService scheduler;

    @Autowired
    public ExternalConnectionWarmup(ObjectProvider<WarmableConnection> connections,
                                    @Value("${app.external-warmup.enabled:}") String enabled,
                                    @Value("${app.instance-name:local}") String instanceName,
                                    @Value("${app.external-warmup.keepalive-interval:" + DEFAULT_INTERVAL_TEXT + "}") Duration keepAliveInterval) {
        this(connections.orderedStream().toList(), resolveEnabled(enabled, instanceName), keepAliveInterval);
    }

    ExternalConnectionWarmup(List<WarmableConnection> connections, boolean enabled, Duration keepAliveInterval) {
        this.connections = connections;
        this.enabled = enabled;
        this.keepAliveInterval = keepAliveInterval;
    }

    /** 설정값이 있으면 그대로, 없으면 운영 서버(app.instance-name=prod)에서만 켠다. */
    static boolean resolveEnabled(String enabledSetting, String instanceName) {
        if (enabledSetting == null || enabledSetting.isBlank()) {
            return "prod".equals(instanceName);
        }
        return Boolean.parseBoolean(enabledSetting.trim());
    }

    /** 이 JVM에서 JDK HttpClient가 쉬는 연결을 두는 시간. -D로 정했으면 그 값, 아니면 JDK 기본값. */
    static Duration effectiveKeepAlive() {
        String value = System.getProperty(KEEPALIVE_PROPERTY);
        if (value == null || value.isBlank()) {
            return JDK_DEFAULT_KEEPALIVE;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return JDK_DEFAULT_KEEPALIVE;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled || connections.isEmpty()) {
            return;
        }
        Duration keepAlive = effectiveKeepAlive();
        if (keepAliveInterval.compareTo(keepAlive) >= 0) {
            log.warn("외부 연결 유지 주기 {}가 JDK 연결 유지 시간 {} 이상이라 쉬는 동안 연결이 끊긴다", keepAliveInterval, keepAlive);
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "external-warmup");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.execute(() -> runSafely(this::warmUpAll));
        if (!keepAliveInterval.isZero() && !keepAliveInterval.isNegative()) {
            long millis = keepAliveInterval.toMillis();
            scheduler.scheduleWithFixedDelay(() -> runSafely(this::keepAliveOnce), millis, millis, TimeUnit.MILLISECONDS);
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

    /** 유지 주기마다 한 번. 테스트에서 직접 부른다. */
    void keepAliveOnce() {
        for (WarmableConnection connection : connections) {
            Result result = warmUp(connection);
            if (result.status() > 0) {
                log.debug("외부 연결 유지: {} status={} {}ms", result.name(), result.status(), result.millis());
            }
        }
    }

    // scheduleWithFixedDelay는 작업이 던지면 다음 주기를 조용히 멈추므로, 무엇이 나도 여기서 끝낸다.
    private static void runSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            log.warn("외부 연결 예열 작업 실패: {}", t.getClass().getSimpleName());
        }
    }

    private Result warmUp(WarmableConnection connection) {
        long start = System.nanoTime();
        String name = "?";
        int status;
        try {
            name = connection.connectionName();
            status = connection.warmUpConnection();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = -1;
        } catch (Throwable t) {
            status = -1;
            log.warn("외부 연결 예열 실패: {} {}", name, t.getClass().getSimpleName());
        }
        return new Result(name, status, (System.nanoTime() - start) / 1_000_000);
    }

    record Result(String name, int status, long millis) {
    }
}

package com.trova.backend.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ExternalConnectionWarmupTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(ExternalConnectionWarmup.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void 한_연결이_실패해도_나머지를_예열하고_예외를_밖으로_던지지_않는다() {
        WarmableConnection failing = connection("Google Places", () -> {
            throw new IOException("연결 실패");
        });
        WarmableConnection ok = connection("카카오 로컬", () -> 401);
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(failing, ok), true, Duration.ZERO);

        List<ExternalConnectionWarmup.Result> results = warmup.warmUpAll();

        assertThat(results).extracting(ExternalConnectionWarmup.Result::name).containsExactly("Google Places", "카카오 로컬");
        assertThat(results).extracting(ExternalConnectionWarmup.Result::status).containsExactly(-1, 401);
    }

    @Test
    void 꺼져_있으면_시작해도_요청을_보내지_않는다() {
        int[] calls = {0};
        WarmableConnection counting = connection("Google Places", () -> {
            calls[0]++;
            return 404;
        });
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(counting), false, Duration.ofSeconds(24));

        warmup.onReady();
        warmup.stop();

        assertThat(calls[0]).isZero();
    }

    @Test
    void 켜져_있으면_시작할_때_한_번_맺고_유지_주기마다_다시_보낸다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WarmableConnection counting = connection("Google Places", () -> {
            calls.incrementAndGet();
            return 404;
        });
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(counting), true, Duration.ofMillis(50));

        warmup.onReady();
        try {
            awaitAtLeast(calls, 4);
        } finally {
            warmup.stop();
        }

        assertThat(calls.get()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void 예열이_Error를_던져도_경고_한_줄씩_남기고_다음_주기를_계속한다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WarmableConnection broken = connection("Google Places", () -> {
            calls.incrementAndGet();
            throw new NoClassDefFoundError("깨진 클래스");
        });
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(broken), true, Duration.ofMillis(50));

        warmup.onReady();
        try {
            awaitAtLeast(calls, 4);
        } finally {
            warmup.stop();
        }

        assertThat(calls.get()).isGreaterThanOrEqualTo(4);
        List<ILoggingEvent> warnings = logs.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertThat(warnings).hasSizeGreaterThanOrEqualTo(3);
        assertThat(warnings.get(0).getFormattedMessage()).isEqualTo("외부 연결 예열 실패: Google Places NoClassDefFoundError");
    }

    @Test
    void 이름을_읽다_런타임_예외가_나도_다음_주기를_계속한다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WarmableConnection broken = new WarmableConnection() {
            @Override
            public String connectionName() {
                calls.incrementAndGet();
                throw new IllegalStateException("이름 없음");
            }

            @Override
            public int warmUpConnection() {
                return 404;
            }
        };
        ExternalConnectionWarmup warmup = new ExternalConnectionWarmup(List.of(broken), true, Duration.ofMillis(50));

        warmup.onReady();
        try {
            awaitAtLeast(calls, 4);
        } finally {
            warmup.stop();
        }

        assertThat(calls.get()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void 기본_유지_주기는_JDK_기본_연결_유지_시간의_80퍼센트다() {
        assertThat(ExternalConnectionWarmup.JDK_DEFAULT_KEEPALIVE).isEqualTo(Duration.ofSeconds(30));
        assertThat(ExternalConnectionWarmup.DEFAULT_INTERVAL).isEqualTo(Duration.ofSeconds(24));
        assertThat(ExternalConnectionWarmup.DEFAULT_INTERVAL).isLessThan(ExternalConnectionWarmup.JDK_DEFAULT_KEEPALIVE);
    }

    @Test
    void 설정이_없으면_운영_서버에서만_켜고_설정이_있으면_그대로_따른다() {
        assertThat(ExternalConnectionWarmup.resolveEnabled("", "prod")).isTrue();
        assertThat(ExternalConnectionWarmup.resolveEnabled(null, "prod")).isTrue();
        assertThat(ExternalConnectionWarmup.resolveEnabled("", "local")).isFalse();
        assertThat(ExternalConnectionWarmup.resolveEnabled("false", "prod")).isFalse();
        assertThat(ExternalConnectionWarmup.resolveEnabled("true", "local")).isTrue();
    }

    private static void awaitAtLeast(AtomicInteger counter, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (counter.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    interface Call {
        int run() throws IOException;
    }

    private static WarmableConnection connection(String name, Call call) {
        return new WarmableConnection() {
            @Override
            public String connectionName() {
                return name;
            }

            @Override
            public int warmUpConnection() throws IOException {
                return call.run();
            }
        };
    }
}

package com.trova.backend.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.trova.backend.limits.HeavyWorkRejectedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/** 의도한 빠른 거절(HEAVY_WORK_BUSY)은 503이어도 WARN을 쌓지 않는다(#593, ADR 0066). */
class ApiErrorsLogLevelTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(ApiErrors.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    void 무거운_요청_거절_503은_INFO이고_다른_5xx는_WARN이다() {
        ApiErrors.logError(503, HeavyWorkRejectedException.CODE);
        ApiErrors.logError(503, "OTHER");
        ApiErrors.logError(500);

        assertThat(appender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.INFO, Level.WARN, Level.WARN);
    }
}

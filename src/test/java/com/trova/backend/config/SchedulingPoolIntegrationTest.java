package com.trova.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * @Scheduled 작업이 스레드 하나를 같이 쓰면 한 작업이 길어질 때 SSE 하트비트(25초)·이벤트 재시도(1초)가 같이 멈췄다(T112).
 * 실제 설정으로 뜬 정기 작업 스케줄러에서, 한 작업이 스레드를 붙잡고 있어도 짧은 주기 작업이 제때 도는지 본다.
 */
@SpringBootTest
class SchedulingPoolIntegrationTest {

    @Autowired private ThreadPoolTaskScheduler taskScheduler;
    @Autowired private ApplicationContext context;

    @Test
    void 정기_작업_스레드는_여러_개라_한_작업이_길어져도_짧은_주기_작업이_제때_돈다() throws Exception {
        assertThat(context.getBeanNamesForType(TaskScheduler.class)).containsExactly("taskScheduler");
        assertThat(taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(3);

        CountDownLatch heavyStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger beats = new AtomicInteger();
        ScheduledFuture<?> heavy = taskScheduler.schedule(() -> {
            heavyStarted.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, Instant.now());
        ScheduledFuture<?> heartbeat = null;
        try {
            assertThat(heavyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            heartbeat = taskScheduler.scheduleAtFixedRate(beats::incrementAndGet, Duration.ofMillis(50));

            // 스레드가 하나였다면 무거운 작업이 끝날 때까지 한 번도 돌지 못한다.
            await().atMost(Duration.ofSeconds(3)).until(() -> beats.get() >= 5);
            assertThat(heavy.isDone()).isFalse();
        } finally {
            release.countDown();
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
        }
    }
}

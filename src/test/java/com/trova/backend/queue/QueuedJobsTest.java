package com.trova.backend.queue;

import com.trova.backend.config.AsyncConfig;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class QueuedJobsTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T03:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };
    private final QueuedJobs queuedJobs = new QueuedJobs(clock);

    /** 서비스의 @Async process(id)와 같은 모양. 실제 pipelineTaskExecutor 설정(AsyncConfig)으로 돈다. */
    static class SlowWork {
        private final CountDownLatch release = new CountDownLatch(1);

        // @Async 프록시는 필드를 갖고 있지 않아 메서드로 연다.
        public void release() {
            release.countDown();
        }

        @Async("pipelineTaskExecutor")
        public void process(Long id) throws InterruptedException {
            release.await(5, TimeUnit.SECONDS);
            if (id < 0) {
                throw new IllegalStateException("DB 연결 끊김");
            }
        }
    }

    @Configuration
    @EnableAsync
    @Import(AsyncConfig.class)
    static class Config {
        @Bean
        SlowWork slowWork() {
            return new SlowWork();
        }
    }

    @Test
    void 실행기에서_차례를_기다리거나_도는_동안만_대기열에_있다고_보고_끝나면_실패해도_지운다() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            SlowWork work = context.getBean(SlowWork.class);
            // 동시 2개라 셋째는 실행기 줄에서 기다린다.
            for (long id : new long[]{1L, 2L, 3L, -4L}) {
                queuedJobs.submit(QueuedJobs.Kind.SHARE, id, () -> {
                    try {
                        work.process(id);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            assertThat(queuedJobs.ids(QueuedJobs.Kind.SHARE)).containsExactlyInAnyOrder(1L, 2L, 3L, -4L);

            work.release();
            await().atMost(Duration.ofSeconds(5)).until(() -> queuedJobs.ids(QueuedJobs.Kind.SHARE).isEmpty());
        }
    }

    @Test
    void 실행기가_가득_차_거절되면_기록을_남기지_않고_예외를_그대로_던진다() {
        assertThatThrownBy(() -> queuedJobs.submit(QueuedJobs.Kind.REPLAN, 7L, () -> {
            throw new TaskRejectedException("full");
        })).isInstanceOf(TaskRejectedException.class);

        assertThat(queuedJobs.isQueued(QueuedJobs.Kind.REPLAN, 7L)).isFalse();
    }

    @Test
    void 넣는_동안이_아니면_실행기에_넣은_작업에_손대지_않는다() {
        Runnable task = () -> { };

        assertThat(QueuedJobs.TRACK_COMPLETION.decorate(task)).isSameAs(task);
    }

    @Test
    void 종류가_다르면_같은_id라도_따로_센다() {
        queuedJobs.add(QueuedJobs.Kind.SHARE, 1L);

        assertThat(queuedJobs.isQueued(QueuedJobs.Kind.SHARE, 1L)).isTrue();
        assertThat(queuedJobs.isQueued(QueuedJobs.Kind.DRAFT, 1L)).isFalse();
        assertThat(queuedJobs.ids(QueuedJobs.Kind.SHARE)).containsExactly(1L);
        assertThat(queuedJobs.ids(QueuedJobs.Kind.DRAFT)).isEmpty();
    }

    @Test
    void 끝을_보지_못한_기록은_믿는_시간이_지나면_대기열에_없다고_본다() {
        // 다른 서버가 Kafka 메시지를 가져간 경우처럼 지우지 못한 기록이 작업을 영원히 PENDING에 두지 않게.
        queuedJobs.add(QueuedJobs.Kind.SHARE, 1L);

        now.set(now.get().plus(QueuedJobs.TRUST_FOR).minusSeconds(1));
        assertThat(queuedJobs.isQueued(QueuedJobs.Kind.SHARE, 1L)).isTrue();
        now.set(now.get().plusSeconds(2));
        assertThat(queuedJobs.isQueued(QueuedJobs.Kind.SHARE, 1L)).isFalse();
        assertThat(queuedJobs.ids(QueuedJobs.Kind.SHARE)).isEmpty();
    }
}

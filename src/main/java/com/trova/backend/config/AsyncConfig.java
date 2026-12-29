package com.trova.backend.config;

import com.trova.backend.queue.QueuedJobs;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class AsyncConfig {

    @Bean("tripEventExecutor")
    public Executor tripEventExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(256);
        executor.setThreadNamePrefix("trip-event-");
        applyGracefulShutdown(executor);
        return executor;
    }

    @Bean("tripKafkaSender")
    public Executor tripKafkaSender() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(256);
        executor.setThreadNamePrefix("trip-kafka-");
        applyGracefulShutdown(executor);
        return executor;
    }

    @Bean("tripDeletionPushExecutor")
    public java.util.concurrent.ExecutorService tripDeletionPushExecutor() {
        return java.util.concurrent.Executors.newSingleThreadExecutor(Thread.ofVirtual().name("trip-deletion-push-", 0).factory());
    }

    @Bean("pipelineTaskExecutor")
    public Executor pipelineTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("pipeline-");
        // 대기열에서 기다리는 작업을 멈춘 작업으로 오인하지 않게 처리가 끝나는 시점을 알린다(ADR 0081).
        executor.setTaskDecorator(QueuedJobs.TRACK_COMPLETION);
        applyGracefulShutdown(executor);
        executor.initialize();
        return executor;
    }

    @Bean("replanTaskExecutor")
    public Executor replanTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("replan-");
        executor.setTaskDecorator(QueuedJobs.TRACK_COMPLETION);
        applyGracefulShutdown(executor);
        executor.initialize();
        return executor;
    }

    // 일정 에이전트 초안(#106). Gemini·Google 호출이 몇 번 이어지는 작업이라 재구성과 같은 작은 풀.
    @Bean("planTaskExecutor")
    public Executor planTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("plan-");
        executor.setTaskDecorator(QueuedJobs.TRACK_COMPLETION);
        applyGracefulShutdown(executor);
        executor.initialize();
        return executor;
    }

    /**
     * 날씨 확인(하루 4번)을 정기 작업 스레드 밖에서 돌린다(T112, ADR 0081). 일차마다 날씨 호출과 태깅(파이썬·Gemini, 최대 2분)이
     * 이어져 몇 분 걸릴 수 있다. 스레드 1개·대기 0이라 앞 회차가 아직 돌면 새 회차는 거절돼 두 번 겹쳐 돌지 않는다.
     * 쉬는 동안은 스레드를 내린다. 내려갈 때 기다리지 않는다(다음 회차가 남은 일차를 다시 본다).
     */
    @Bean("weatherCheckExecutor")
    public Executor weatherCheckExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setThreadNamePrefix("weather-check-");
        executor.initialize();
        return executor;
    }

    // 웹 푸시 발송(#185). 알림 하나에 기기 몇 개라 짧은 HTTP 요청뿐 — 작은 풀, 쉬면 스레드를 내린다(운영 956MB).
    @Bean("tripPushExecutor")
    public Executor tripPushExecutor() {
        return pushExecutor("trip-push-", new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean("pushTaskExecutor")
    public Executor pushTaskExecutor() {
        return pushExecutor("push-", new ThreadPoolExecutor.DiscardOldestPolicy());
    }

    private Executor pushExecutor(String threadPrefix, java.util.concurrent.RejectedExecutionHandler onFull) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix(threadPrefix);
        executor.setRejectedExecutionHandler(onFull);
        applyGracefulShutdown(executor);
        executor.initialize();
        return executor;
    }

    /**
     * 영상 하나의 장소별 카카오 검색을 동시에 보내는 풀(#7). process()가 도는 pipelineTaskExecutor에 같이 넣으면
     * 그 풀의 스레드가 자기가 넣은 하위 작업을 기다리며 서로 자리를 막으므로 따로 둔다.
     * 큐가 다 차기 전에는 core 수까지만 스레드가 뜨므로 core=max로 동시 요청 수(8)를 고정하고,
     * 쉬는 동안은 스레드를 내려 메모리가 작은 운영 서버(956MB)에 상주시키지 않는다.
     */
    @Bean("geocodingTaskExecutor")
    public Executor geocodingTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(8);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("geocoding-");
        applyGracefulShutdown(executor);
        executor.initialize();
        return executor;
    }

    /**
     * 재시작·배포 때 진행 중이거나 대기열에 있는 작업을 최대 60초 기다린 뒤 내려간다(#43). 기다리지 않으면
     * 작업이 DB에 PENDING/PROCESSING으로 남는다 — 60초 안에 못 끝낸 작업은 OrphanedJobRecoveryService가 정리한다.
     * 영상 처리 실측 중앙값 26초·재구성 최대 38초 기준.
     */
    private static void applyGracefulShutdown(ThreadPoolTaskExecutor executor) {
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
    }
}

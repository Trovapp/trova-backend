package com.trova.backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * @Scheduled 정기 작업 스레드(T112, ADR 0081). Spring 기본은 1개라 한 작업이 길어지면 SSE 하트비트(25초)·이벤트 재시도(1초)·
 * 자동 초안 페이서(5초)·멈춘 작업 다시 보내기가 그동안 같이 멈췄다.
 * 외부 호출이 긴 날씨 확인은 weatherCheckExecutor로 따로 빼고, 나머지는 짧은 작업이라 3개면 서로 막지 않는다(운영 956MB라 몇 개만).
 * 같은 작업이 겹쳐 돌지는 않는다. Spring은 한 @Scheduled 작업의 다음 회차를 앞 회차가 끝난 뒤에 잡는다.
 *
 * 설정 파일이 아니라 코드에 두는 이유: 시험은 자기 application.yml을 써서 운영 설정의 spring.task.scheduling 값이 시험에 닿지 않는다.
 * 이름이 taskScheduler인 빈이 있으면 Boot 기본 스케줄러는 만들어지지 않고 @Scheduled가 이 빈을 쓴다.
 */
@Configuration
public class SchedulingConfig {

    @Bean("taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler(@Value("${app.scheduling.pool-size:3}") int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("scheduling-");
        return scheduler;
    }
}

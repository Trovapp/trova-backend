package com.trova.backend.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 같은 영상 맡기의 정기 늘리기·청소(#718)가 시험 중에는 돌지 않게 시험 설정에서 아주 길게 둔다(#726).
 * Hibernate 통계는 스레드를 가리지 않고 세서, 청소 한 번(만료 임대 조회, 대표 없는 대기 줄 조회 두 문장)이
 * DB 문장 수를 세는 시험에 끼면 기대 수가 어긋났다. 청소·늘리기 자체는 시험이 메서드를 직접 부른다.
 * 기본 시험 컨텍스트에 이 두 작업이 하루 넘게 잡혀 있는지 본다. 시험 실행 하나는 하루를 넘지 않는다.
 */
@SpringBootTest
class AnalysisClaimTestScheduleTest {

    private static final Duration LONGER_THAN_TEST_RUN = Duration.ofDays(1);

    @Autowired
    private List<ScheduledTaskHolder> holders;

    @Test
    void 시험_설정에서는_맡기_청소와_임대_늘리기가_시험_도중에_돌지_않는다() {
        List<FixedDelayTask> claimTasks = holders.stream()
                .flatMap(holder -> holder.getScheduledTasks().stream())
                .map(ScheduledTask::getTask)
                .filter(task -> task instanceof FixedDelayTask)
                .map(task -> (FixedDelayTask) task)
                .filter(task -> task.toString().endsWith("AnalysisClaimService.sweep")
                        || task.toString().endsWith("AnalysisClaimService.heartbeat"))
                .toList();

        assertThat(claimTasks).hasSize(2);
        assertThat(claimTasks).allSatisfy(task -> {
            assertThat(task.getInitialDelayDuration()).isGreaterThanOrEqualTo(LONGER_THAN_TEST_RUN);
            assertThat(task.getIntervalDuration()).isGreaterThanOrEqualTo(LONGER_THAN_TEST_RUN);
        });
    }
}

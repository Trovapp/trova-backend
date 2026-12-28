package com.trova.backend.service;

import com.trova.backend.config.AsyncConfig;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.repository.ItineraryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WeatherCheckSchedulerTest {

    @Mock private ItineraryRepository itineraryRepository;
    @Mock private WeatherRecoveryService weatherRecoveryService;

    @Test
    void 검사_범위의_오늘은_서버_시간대가_아니라_한국_날짜다() {
        // UTC 9/28 16:00 = 한국 시간 9/29 01:00. 서버가 UTC여도 "오늘"은 9/29여야 한다(#39).
        Clock clock = Clock.fixed(Instant.parse("2026-09-28T16:00:00Z"), ZoneId.of("Asia/Seoul"));
        WeatherCheckScheduler scheduler = new WeatherCheckScheduler(itineraryRepository, weatherRecoveryService, clock, Runnable::run);
        when(itineraryRepository.findByDateBetween(LocalDate.of(2026, 9, 29), LocalDate.of(2026, 10, 4)))
                .thenReturn(List.of());

        scheduler.checkUpcomingItineraries();

        verify(itineraryRepository).findByDateBetween(LocalDate.of(2026, 9, 29), LocalDate.of(2026, 10, 4));
    }

    @Test
    void 날씨_확인은_한국_시간_8_12_16_20시에만_돈다() throws Exception {
        Scheduled scheduled = WeatherCheckScheduler.class.getMethod("checkUpcomingItineraries")
                .getAnnotation(Scheduled.class);
        assertThat(scheduled.cron()).isEqualTo("0 0 8,12,16,20 * * *");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }

    @Test
    void 날씨_확인이_오래_걸려도_정기_작업_스레드는_바로_돌려주고_겹친_회차는_건너뛴다() throws Exception {
        // 일차마다 날씨 호출과 태깅(최대 2분)이 이어지는 상황을 막힌 조회로 흉내 낸다.
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(itineraryRepository.findByDateBetween(any(), any())).thenAnswer(invocation -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.<Itinerary>of();
        });
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) new AsyncConfig().weatherCheckExecutor();
        WeatherCheckScheduler scheduler = new WeatherCheckScheduler(itineraryRepository, weatherRecoveryService,
                Clock.system(ZoneId.of("Asia/Seoul")), executor);
        try {
            long before = System.nanoTime();
            scheduler.checkUpcomingItineraries();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            // 정기 작업 스레드는 날씨 확인이 끝나기를 기다리지 않는다.
            assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(1));

            // 앞 회차가 아직 돌고 있으면 새 회차는 겹쳐 돌지 않는다.
            scheduler.checkUpcomingItineraries();
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).until(() -> executor.getActiveCount() == 0);
            verify(itineraryRepository, times(1)).findByDateBetween(any(), any());

            // 끝난 뒤의 다음 회차는 돈다.
            scheduler.checkUpcomingItineraries();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(
                    () -> verify(itineraryRepository, times(2)).findByDateBetween(any(), any()));
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }
}

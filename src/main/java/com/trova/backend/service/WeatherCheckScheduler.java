package com.trova.backend.service;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.repository.ItineraryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * startDate가 설정된 Trip의 앞으로 며칠(OpenWeatherMap 무료 티어 예보 범위 = 5일)
 * 안에 있는 일차만 주기적으로 스캔해서 날씨를 체크한다.
 *
 * 하루 4번(8·12·16·20시, 한국 시간) — 웹 푸시가 밤에 가지 않게(#185). 횟수는 예전 4시간 주기와 같고
 * Trova 실사용 트래픽으로 재검증한 적은 아직 없음(0-5 원칙).
 *
 * 일차마다 날씨 호출과 태깅이 이어져 몇 분 걸릴 수 있어 정기 작업 스레드에서 돌리지 않고 weatherCheckExecutor에 넘긴다
 * (T112, ADR 0081). 정기 작업 스레드를 붙잡으면 SSE 하트비트·이벤트 재시도 같은 짧은 주기 작업이 그동안 멈춘다.
 * 앞 회차가 아직 돌고 있으면 새 회차는 건너뛴다(겹쳐 돌지 않게).
 */
@Component
public class WeatherCheckScheduler {

    private static final Logger log = LoggerFactory.getLogger(WeatherCheckScheduler.class);

    // OpenWeatherMap 무료 티어 "5 day / 3 hour forecast"의 예보 범위에 맞춘 상한.
    private static final int FORECAST_HORIZON_DAYS = 5;

    private final ItineraryRepository itineraryRepository;
    private final WeatherRecoveryService weatherRecoveryService;
    private final Clock clock;
    private final Executor executor;

    public WeatherCheckScheduler(
            ItineraryRepository itineraryRepository, WeatherRecoveryService weatherRecoveryService, Clock clock,
            @Qualifier("weatherCheckExecutor") Executor executor
    ) {
        this.itineraryRepository = itineraryRepository;
        this.weatherRecoveryService = weatherRecoveryService;
        this.clock = clock;
        this.executor = executor;
    }

    // 웹 푸시(#185)가 밤에 가지 않게 하루 4번을 정해진 시각으로. 예전엔 서버를 켠 때부터 4시간마다라 새벽에도 돌았다.
    @Scheduled(cron = "0 0 8,12,16,20 * * *", zone = "Asia/Seoul")
    public void checkUpcomingItineraries() {
        try {
            executor.execute(this::checkNow);
        } catch (TaskRejectedException e) {
            log.warn("날씨 스케줄러: 앞 회차가 아직 돌고 있어 이번 회차는 건너뜀");
        }
    }

    void checkNow() {
        LocalDate today = LocalDate.now(clock); // 한국 날짜 기준(ClockConfig)
        LocalDate horizon = today.plusDays(FORECAST_HORIZON_DAYS);
        List<Itinerary> upcoming = itineraryRepository.findByDateBetween(today, horizon);

        if (upcoming.isEmpty()) {
            return;
        }
        log.info("날씨 스케줄러: 예보 범위 안 일차 {}개 체크 시작", upcoming.size());
        int notified = 0;
        for (Itinerary itinerary : upcoming) {
            try {
                if (weatherRecoveryService.checkAndNotify(itinerary).isPresent()) {
                    notified++;
                }
            } catch (Exception e) {
                log.warn("날씨 체크 실패(itineraryId={}) — 다음 일차로 계속 진행", itinerary.getId(), e);
            }
        }
        log.info("날씨 스케줄러: 완료, 알림 {}건 생성", notified);
    }
}

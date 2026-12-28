package com.trova.backend.service;

import com.trova.backend.config.ClockConfig;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Notification;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.pipeline.PlaceTaggingRunner;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.NotificationRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.support.Cleanups;
import com.trova.backend.weather.OpenWeatherApiClient;
import com.trova.backend.weather.OpenWeatherForecastResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

/**
 * 여행 만들기를 한 묶음으로 저장하고, 영상 확정과 비 알림이 겹쳐도 하나만 남는지(T111).
 * 요청은 테스트 트랜잭션 없이 운영처럼 각자 트랜잭션에서 돈다. 동시 시험은 잠금이 없으면 두 스레드가 같은 지점을
 * 함께 지나도록 장벽(CyclicBarrier)을 건다. 잠금이 있으면 둘째 스레드가 잠금에서 기다리므로 첫 스레드는 장벽에서
 * 잠깐 기다린 뒤 혼자 지나간다.
 */
@SpringBootTest
class TripAtomicSaveConcurrencyTest {

    // 잠금이 있을 때 먼저 잠근 스레드가 장벽에서 기다리는 시간. 둘째 스레드의 잠금 대기가 DB 잠금 시간 제한보다 짧아야 한다.
    private static final long LOCKED_BARRIER_WAIT_MS = 300;

    @Autowired private TripService tripService;
    @Autowired private WeatherRecoveryService weatherRecoveryService;
    @Autowired private UserRepository userRepository;
    @Autowired private TripRepository tripRepository;
    @Autowired private SavedPlaceRepository savedPlaceRepository;
    @Autowired private JdbcTemplate jdbc;

    @MockitoSpyBean private NotificationRepository notificationRepository;

    @MockitoSpyBean private ItineraryRepository itineraryRepository;
    @MockitoSpyBean private TripPlaceRepository tripPlaceRepository;
    @MockitoSpyBean private ProcessingJobRepository processingJobRepository;

    // embedding 칸은 pgvector라 H2 스키마에 없다. 외부 API(날씨·Gemini 태깅)는 부르지 않는다.
    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;
    @MockitoBean private OpenWeatherApiClient openWeatherApiClient;
    @MockitoBean private PlaceTaggingRunner placeTaggingRunner;

    private final Cleanups cleanups = new Cleanups();

    @AfterEach
    void cleanUp() {
        cleanups.runAll();
    }

    private User newUser() {
        User user = userRepository.save(new User("google", "t111-" + UUID.randomUUID(), "T111", null));
        cleanups.add(() -> {
            for (Trip trip : tripRepository.findByUserOrderByCreatedAtDesc(user)) {
                tripService.deleteTrip(user, trip.getId());
            }
            jdbc.update("delete from saved_places where user_id=?", user.getId());
            jdbc.update("delete from processing_jobs where user_id=?", user.getId());
            userRepository.deleteById(user.getId());
        });
        return user;
    }

    private long itineraryCount() {
        return jdbc.queryForObject("select count(*) from itineraries", Long.class);
    }

    private long tripPlaceCount() {
        return jdbc.queryForObject("select count(*) from trip_places", Long.class);
    }

    @Test
    void 직접_만들기에서_일차_저장이_중간에_실패하면_여행이_남지_않는다() {
        User user = newUser();
        long itinerariesBefore = itineraryCount();
        doThrow(new DataAccessResourceFailureException("연결 끊김 흉내"))
                .when(itineraryRepository).save(argThat((Itinerary i) -> i != null && i.getDay() == 2));

        LocalDate start = LocalDate.of(2027, 3, 1);
        assertThatThrownBy(() -> tripService.createTrip(user, "부산 여행", start, start.plusDays(2)))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(tripRepository.findByUserOrderByCreatedAtDesc(user)).isEmpty();
        assertThat(itineraryCount()).isEqualTo(itinerariesBefore);
    }

    @Test
    void 영상_확정에서_장소_저장이_중간에_실패하면_여행이_남지_않는다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/t111-fail", SourcePlatform.YOUTUBE));
        savedPlaceRepository.save(new SavedPlace(job, user, "첫째 장소", "부산", "cafe", 35.1, 129.0, 1, 1));
        savedPlaceRepository.save(new SavedPlace(job, user, "둘째 장소", "부산", "cafe", 35.2, 129.1, 2, 1));
        long itinerariesBefore = itineraryCount();
        long placesBefore = tripPlaceCount();
        doThrow(new DataAccessResourceFailureException("연결 끊김 흉내"))
                .when(tripPlaceRepository).save(argThat((TripPlace p) -> p != null && "둘째 장소".equals(p.getPlaceName())));

        assertThatThrownBy(() -> tripService.confirmVideoTrip(user, job, "부산 여행", null))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(tripRepository.findByUserOrderByCreatedAtDesc(user)).isEmpty();
        assertThat(itineraryCount()).isEqualTo(itinerariesBefore);
        assertThat(tripPlaceCount()).isEqualTo(placesBefore);
    }

    @Test
    void 같은_영상_확정이_동시에_두_번_와도_여행은_하나다() throws Exception {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/t111-race", SourcePlatform.YOUTUBE));
        savedPlaceRepository.save(new SavedPlace(job, user, "해운대", "부산", "beach", 35.15, 129.16, 1, 1));
        // 이미 만든 여행을 찾는 조회에 장벽을 건다. 잠금이 없으면 두 요청이 함께 "없음"을 보고 둘 다 만든다.
        CyclicBarrier bothChecking = new CyclicBarrier(2);
        List<ProcessingJob> jobs = List.of(job);
        doAnswer(inv -> {
            awaitQuietly(bothChecking);
            return jobs;
        }).when(processingJobRepository).findByUserOrderByCreatedAtDescIdDesc(any());

        List<Trip> trips = race(
                () -> tripService.confirmVideoTrip(user, job, "부산 여행", null),
                () -> tripService.confirmVideoTrip(user, job, "부산 여행", null));

        assertThat(trips.get(0).getId()).isEqualTo(trips.get(1).getId());
        assertThat(tripRepository.findByUserOrderByCreatedAtDesc(user)).hasSize(1);
    }

    @Test
    void 같은_일차_날씨_확인이_동시에_두_번_와도_알림은_하나다() throws Exception {
        User user = newUser();
        Itinerary day = rainyDay(user);
        // 날씨 호출에서 두 요청을 만나게 한다. 둘 다 "알림 없음"을 본 뒤라 저장 직전 확인만으로는 둘 다 저장했다.
        CyclicBarrier bothFetched = new CyclicBarrier(2);
        OpenWeatherForecastResponse rain = forecast(day.getDate(), 0.9);
        doAnswer(inv -> {
            bothFetched.await(5, TimeUnit.SECONDS);
            return rain;
        }).when(openWeatherApiClient).forecast(anyDouble(), anyDouble());

        List<WeatherRecoveryService.Check> checks = race(
                () -> weatherRecoveryService.check(day),
                () -> weatherRecoveryService.check(day));

        assertThat(checks).extracting(WeatherRecoveryService.Check::outcome).containsExactlyInAnyOrder(
                WeatherRecoveryService.Outcome.NOTIFIED, WeatherRecoveryService.Outcome.ALREADY_NOTIFIED);
        assertThat(notificationRepository.findByItinerary(day)).hasSize(1);
    }

    @Test
    void 예전_경합으로_알림이_둘_남은_일차도_날씨_확인과_여행_삭제가_된다() {
        User user = newUser();
        Itinerary day = rainyDay(user);
        Long placeId = tripPlaceRepository.findByItineraryOrderByVisitOrder(day).get(0).getId();
        notificationRepository.save(new Notification(user, day, "비 소식이 있어요", "첫째", 0.9, placeId));
        notificationRepository.save(new Notification(user, day, "비 소식이 있어요", "둘째", 0.9, placeId));

        assertThat(weatherRecoveryService.check(day).outcome())
                .isEqualTo(WeatherRecoveryService.Outcome.ALREADY_NOTIFIED);
        assertThat(tripService.deleteTrip(user, day.getTrip().getId())).isTrue();

        assertThat(tripRepository.findById(day.getTrip().getId())).isEmpty();
        assertThat(notificationRepository.findByItinerary(day)).isEmpty();
    }

    @Test
    void 날씨를_보는_사이_여행_날짜를_바꾸면_옛_날짜_비_알림이_남지_않는다() {
        User user = newUser();
        Itinerary day = rainyDay(user);
        LocalDate oldDate = day.getDate();
        // 날씨 호출이 도는 동안 다른 기기에서 날짜를 바꿔 커밋한다. 예보는 옛 날짜 기준이라 비가 온다.
        OpenWeatherForecastResponse rain = forecast(oldDate, 0.9);
        doAnswer(inv -> {
            tripService.setDates(user, day.getTrip().getId(), oldDate.plusDays(3));
            return rain;
        }).when(openWeatherApiClient).forecast(anyDouble(), anyDouble());

        WeatherRecoveryService.Check check = weatherRecoveryService.check(day);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.DATE_CHANGED);
        assertThat(notificationRepository.findByItinerary(day)).isEmpty();
    }

    @Test
    void 날짜_변경이_알림을_읽은_뒤_비_알림이_끼어들어도_옛_날짜_알림이_남지_않는다() throws Exception {
        User user = newUser();
        Itinerary day = rainyDay(user);
        LocalDate oldDate = day.getDate();
        Long tripId = day.getTrip().getId();
        // 날짜 변경이 지울 알림을 읽은 직후 멈추고, 그 사이 날씨 확인이 저장까지 가게 한다. 날짜 변경이 여행 행을 먼저 잡지
        // 않으면 날씨 확인은 아직 커밋 전인 옛 날짜를 보고 저장하고, 날짜 변경은 그 알림을 못 본 채 커밋한다.
        CountDownLatch datesRead = new CountDownLatch(1);
        CountDownLatch weatherDone = new CountDownLatch(1);
        AtomicBoolean paused = new AtomicBoolean();
        // 저장소는 인터페이스라 진짜 메서드를 부를 수 없어, 읽은 알림을 지우는 자리에서 멈춘 뒤 같은 줄을 직접 지운다.
        doAnswer(inv -> {
            if (paused.compareAndSet(false, true)) {
                datesRead.countDown();
                weatherDone.await(LOCKED_BARRIER_WAIT_MS, TimeUnit.MILLISECONDS);
            }
            Iterable<Notification> read = inv.getArgument(0);
            for (Notification notification : read) {
                jdbc.update("delete from notifications where id=?", notification.getId());
            }
            return null;
        }).when(notificationRepository).deleteAll(any(Iterable.class));
        OpenWeatherForecastResponse rain = forecast(oldDate, 0.9);
        doAnswer(inv -> {
            datesRead.await(5, TimeUnit.SECONDS);
            return rain;
        }).when(openWeatherApiClient).forecast(anyDouble(), anyDouble());

        List<Object> results = race(
                () -> {
                    WeatherRecoveryService.Check check = weatherRecoveryService.check(day);
                    weatherDone.countDown();
                    return check;
                },
                () -> tripService.setDates(user, tripId, oldDate.plusDays(3)));

        assertThat(((WeatherRecoveryService.Check) results.get(0)).outcome())
                .isEqualTo(WeatherRecoveryService.Outcome.DATE_CHANGED);
        assertThat(notificationRepository.findByItinerary(day)).isEmpty();
    }

    /** 내일 날짜의 1일차에 좌표가 있는 실외 장소 하나. 태깅을 이미 해 두어 Gemini 태깅을 부르지 않는다. */
    private Itinerary rainyDay(User user) {
        LocalDate tomorrow = LocalDate.now(ClockConfig.SERVICE_ZONE).plusDays(1);
        Trip trip = tripService.createTrip(user, "비 여행", tomorrow, tomorrow);
        Itinerary day = itineraryRepository.findByTripOrderByDay(trip).get(0);
        TripPlace place = new TripPlace(day, "해운대", "부산", "beach", 35.15, 129.16, null, "부산", 1,
                PlaceSource.NORMAL, null);
        place.applySpace("OUTDOOR");
        tripPlaceRepository.save(place);
        return day;
    }

    private static OpenWeatherForecastResponse forecast(LocalDate date, double pop) {
        long noon = date.atTime(LocalTime.NOON).atZone(ClockConfig.SERVICE_ZONE).toEpochSecond();
        return new OpenWeatherForecastResponse(List.of(new OpenWeatherForecastResponse.Entry(noon, "", pop)));
    }

    /** 상대를 잠깐 기다린다. 잠금 때문에 상대가 오지 못하면 혼자 지나간다. */
    private static void awaitQuietly(CyclicBarrier barrier) throws InterruptedException {
        try {
            barrier.await(LOCKED_BARRIER_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | BrokenBarrierException alone) {
            // 상대가 잠금에서 기다리는 중이다. 장벽은 깨진 채로 두어 상대도 기다리지 않고 지나가게 한다.
        }
    }

    /** 작업들을 출발 신호에 맞춰 동시에 돌리고 결과를 순서대로 돌려준다. */
    @SafeVarargs
    private static <T> List<T> race(Callable<T>... tasks) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.length)) {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    go.await(5, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}

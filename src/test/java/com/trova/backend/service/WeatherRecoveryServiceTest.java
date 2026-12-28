package com.trova.backend.service;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Notification;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.pipeline.PlaceTag;
import com.trova.backend.pipeline.PlaceTaggingRunner;
import com.trova.backend.push.RainNotificationCreatedEvent;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.NotificationRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.weather.OpenWeatherApiClient;
import com.trova.backend.weather.OpenWeatherForecastResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WeatherRecoveryServiceTest {

    @Mock private TripPlaceRepository tripPlaceRepository;
    @Mock private PlaceTaggingRunner placeTaggingRunner;
    @Mock private OpenWeatherApiClient openWeatherApiClient;
    @Mock private NotificationRepository notificationRepository;
    @Mock private ApplicationEventPublisher events;
    @Mock private TripRepository tripRepository;
    @Mock private ItineraryRepository itineraryRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private WeatherRecoveryService service;

    private final User user = new User("google", "weather-test", "테스트유저", null);
    private final Trip trip = new Trip(user, "여행", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 1));
    private final Itinerary itinerary = new Itinerary(trip, 1, LocalDate.of(2026, 10, 1));

    private TripPlace outdoorPlace(String space) {
        TripPlace p = new TripPlace(itinerary, "해운대", "부산", "beach", 35.15, 129.16, null, "부산 해운대", 1, PlaceSource.VIDEO, null);
        if (space != null) {
            p.applySpace(space);
        }
        return p;
    }

    private void setUp() {
        service = new WeatherRecoveryService(
                tripPlaceRepository, placeTaggingRunner, openWeatherApiClient, notificationRepository, events,
                tripRepository, itineraryRepository, transactionManager);
        // 저장 직전 잠금 확인: 여행과 일차가 그대로 있다. 알림을 만들지 않는 시험은 이 확인까지 가지 않는다.
        lenient().when(tripRepository.lockById(any())).thenReturn(Optional.of(trip));
        lenient().when(itineraryRepository.findById(any())).thenReturn(Optional.of(itinerary));
    }

    /**
     * 실제 OpenWeather 응답처럼 dt(유닉스 시각)와 dt_txt(UTC 문자열)를 서로 맞춰 만든다.
     * 인자는 한국 시간 — 예: "2026-10-01T03:00"은 dt_txt "2026-09-30 18:00:00"이 된다.
     */
    private static OpenWeatherForecastResponse.Entry forecastAtKst(String kstDateTime, double pop) {
        Instant instant = LocalDateTime.parse(kstDateTime).atZone(ZoneId.of("Asia/Seoul")).toInstant();
        String dtTextUtc = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC).format(instant);
        return new OpenWeatherForecastResponse.Entry(instant.getEpochSecond(), dtTextUtc, pop);
    }

    private void setId(Object entity, Long id) {
        try {
            Field field = entity.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void 실외_장소가_있고_강수확률이_높으면_알림을_생성한다() {
        setUp();
        TripPlace place = outdoorPlace("OUTDOOR");
        setId(place, 42L);
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(place));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8)
        )));
        when(notificationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isPresent();
        assertThat(result.get().getPrecipitationProb()).isEqualTo(0.8);
        assertThat(result.get().getTripPlaceId()).isEqualTo(42L);
        verify(placeTaggingRunner, never()).run(any(), anyLong());
        // 새 비 알림은 웹 푸시(#185)로도 — 문구에 쓸 값을 담는다.
        ArgumentCaptor<RainNotificationCreatedEvent> captor = ArgumentCaptor.forClass(RainNotificationCreatedEvent.class);
        verify(events).publishEvent(captor.capture());
        assertThat(captor.getValue().tripTitle()).isEqualTo("여행");
        assertThat(captor.getValue().placeName()).isEqualTo("해운대");
        assertThat(captor.getValue().tripPlaceId()).isEqualTo(42L);
        assertThat(captor.getValue().pop()).isEqualTo(0.8);
    }

    @Test
    void 다음날_새벽에만_비가_오면_알림을_만들지_않는다() {
        // 한국 시간 10/2 03시 예보는 dt_txt가 "2026-10-01 18:00:00"(UTC)라, UTC 문자열로 날짜를 비교하면
        // 10/1 일정의 비로 잘못 잡혔다(#39).
        setUp();
        TripPlace place = outdoorPlace("OUTDOOR");
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(place));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.1),
                forecastAtKst("2026-10-02T03:00", 0.9)
        )));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isEmpty();
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void 당일_새벽_비도_그날_일정의_비로_판단한다() {
        // 한국 시간 10/1 03시 예보는 dt_txt가 "2026-09-30 18:00:00"(UTC)라 예전에는 빠졌다(#39).
        setUp();
        TripPlace place = outdoorPlace("OUTDOOR");
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(place));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T03:00", 0.9),
                forecastAtKst("2026-10-01T12:00", 0.1)
        )));
        when(notificationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isPresent();
        assertThat(result.get().getPrecipitationProb()).isEqualTo(0.9);
    }

    @Test
    void 태그가_없으면_먼저_태깅하고_판단한다() {
        setUp();
        TripPlace untagged = outdoorPlace(null);
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(untagged));
        when(placeTaggingRunner.run(any(), anyLong())).thenReturn(List.of(new PlaceTag(0, "CALM", "OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.9)
        )));
        when(notificationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isPresent();
        assertThat(untagged.getSpace()).isEqualTo("OUTDOOR");
        verify(tripPlaceRepository).saveAll(List.of(untagged));
    }

    @Test
    void 실외_장소가_없으면_알림을_만들지_않는다() {
        setUp();
        TripPlace indoor = outdoorPlace("INDOOR");
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(indoor));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isEmpty();
        verify(openWeatherApiClient, never()).forecast(anyDouble(), anyDouble());
    }

    @Test
    void 강수확률이_낮으면_알림을_만들지_않는다() {
        setUp();
        TripPlace place = outdoorPlace("OUTDOOR");
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(place));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.1)
        )));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isEmpty();
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void 이미_알림이_있으면_다시_만들지_않는다() {
        setUp();
        Notification existing = new Notification(user, itinerary, "t", "b", 0.9, 1L);
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of(existing));

        Optional<Notification> result = service.checkAndNotify(itinerary);

        assertThat(result).isEmpty();
        verify(tripPlaceRepository, never()).findByItineraryOrderByVisitOrder(any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    void 날짜가_없는_Itinerary는_바로_스킵한다() {
        setUp();
        Itinerary noDate = new Itinerary(trip, 1, null);

        Optional<Notification> result = service.checkAndNotify(noDate);

        assertThat(result).isEmpty();
        verifyNoInteractions(notificationRepository, tripPlaceRepository, openWeatherApiClient);
    }

    // ---- 날씨 확인 결과를 이유 하나로(#202) ----

    @Test
    void 비_소식이_없으면_가장_높은_강수확률과_함께_알려준다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.2))));

        WeatherRecoveryService.Check check = service.check(itinerary);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.NO_RAIN);
        assertThat(check.message()).isEqualTo("이날은 비 소식이 없어요(강수확률 최고 20%).");
    }

    @Test
    void 실외_장소가_없으면_비가_와도_괜찮다고_알려준다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("INDOOR")));

        assertThat(service.check(itinerary).message()).isEqualTo("이날 일정은 모두 실내라 비가 와도 괜찮아요.");
    }

    @Test
    void 예보_범위_밖이면_아직_예보가_없다고_알려준다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-09-20T12:00", 0.9))));

        assertThat(service.check(itinerary).message()).isEqualTo("아직 이날 예보가 없어요. 5일 안으로 다가오면 다시 확인해 주세요.");
    }

    @Test
    void 이미_알림이_있으면_알림에서_보라고_알려준다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(
                List.of(new Notification(user, itinerary, "t", "b", 0.9, 1L)));

        assertThat(service.check(itinerary).message()).isEqualTo("이미 비 소식 알림이 있어요. 알림에서 실내 대안을 볼 수 있어요.");
    }

    @Test
    void 알림을_만들면_앱_안_알림도_사람이_읽는_날짜로() {
        setUp();
        TripPlace place = outdoorPlace("OUTDOOR");
        setId(place, 42L);
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(place));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8))));
        when(notificationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        WeatherRecoveryService.Check check = service.check(itinerary);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.NOTIFIED);
        assertThat(check.notification().getBody()).isEqualTo("10월 1일(목) 강수확률 80%예요. 해운대 근처 실내 대안을 확인해보세요.");
        assertThat(check.message()).isEqualTo("비 소식이 있어 알림을 만들었어요. 알림에서 실내 대안을 볼 수 있어요.");
    }

    @Test
    void 날씨를_보는_사이_다른_요청이_알림을_만들었으면_저장하지_않는다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(
                List.of(), List.of(new Notification(user, itinerary, "t", "b", 0.9, 1L)));
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8))));

        WeatherRecoveryService.Check check = service.check(itinerary);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.ALREADY_NOTIFIED);
        verify(notificationRepository, never()).save(any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    void 날씨를_보는_사이_여행이_지워졌으면_저장하지_않는다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8))));
        when(tripRepository.lockById(any())).thenReturn(Optional.empty());

        WeatherRecoveryService.Check check = service.check(itinerary);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.GONE);
        assertThat(check.notification()).isNull();
        assertThat(check.message()).isEqualTo("그사이 여행이나 일정이 지워졌어요.");
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void 날씨를_보는_사이_일차가_지워졌으면_지워졌다고_알려준다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8))));
        when(itineraryRepository.findById(any())).thenReturn(Optional.empty());

        assertThat(service.check(itinerary).outcome()).isEqualTo(WeatherRecoveryService.Outcome.GONE);
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void 날씨를_보는_사이_여행_날짜가_바뀌었으면_옛_날짜_알림을_저장하지_않는다() {
        setUp();
        when(notificationRepository.findByItinerary(itinerary)).thenReturn(List.of());
        when(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary)).thenReturn(List.of(outdoorPlace("OUTDOOR")));
        when(openWeatherApiClient.forecast(35.15, 129.16)).thenReturn(new OpenWeatherForecastResponse(List.of(
                forecastAtKst("2026-10-01T12:00", 0.8))));
        Itinerary moved = new Itinerary(trip, 1, LocalDate.of(2026, 10, 5));
        when(itineraryRepository.findById(any())).thenReturn(Optional.of(moved));

        WeatherRecoveryService.Check check = service.check(itinerary);

        assertThat(check.outcome()).isEqualTo(WeatherRecoveryService.Outcome.DATE_CHANGED);
        assertThat(check.message()).isEqualTo("그사이 여행 날짜가 바뀌었어요. 날씨를 다시 확인해 주세요.");
        verify(notificationRepository, never()).save(any());
        verify(events, never()).publishEvent(any());
    }
}

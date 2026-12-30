package com.trova.backend.service;

import com.trova.backend.entity.*;
import com.trova.backend.recommendation.GooglePlacesApiClient;
import com.trova.backend.recommendation.GooglePlacesNearbySearchResponse;
import com.trova.backend.repository.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
@SpringBootTest
class TripServiceIntegrationTest {

    private static final String PROVIDER_USER_ID = "trip-service-integration-1";

    @Autowired
    private TripService tripService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ProcessingJobRepository processingJobRepository;

    @Autowired
    private SavedPlaceRepository savedPlaceRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TripRepository tripRepository;

    @Autowired
    private ItineraryRepository itineraryRepository;

    @Autowired
    private TripPlaceRepository tripPlaceRepository;

    @Autowired
    private PlaceRepository placeRepository;

    @Autowired
    private UserPreferenceSignalRepository userPreferenceSignalRepository;

    @MockitoSpyBean
    private TripReplanJobRepository tripReplanJobRepository;

    @Autowired
    private NotificationRepository notificationRepository;

    @MockitoBean
    private GooglePlacesApiClient googlePlacesApiClient;

    @MockitoBean
    private com.trova.backend.recommendation.PlaceEmbeddingService placeEmbeddingService;

    @AfterEach
    void tearDown() {
        userRepository.findByProviderAndProviderUserId("google", PROVIDER_USER_ID)
                .ifPresent(user -> {
                    userPreferenceSignalRepository.deleteAll(
                            userPreferenceSignalRepository.findAll().stream()
                                    .filter(s -> s.getUser().getId().equals(user.getId()))
                                    .toList());
                    notificationRepository.deleteAll(notificationRepository.findAll().stream()
                            .filter(n -> n.getUser().getId().equals(user.getId()))
                            .toList());
                    tripRepository.findByUserOrderByCreatedAtDesc(user).forEach(trip -> {
                        itineraryRepository.findByTripOrderByDay(trip).forEach(itinerary -> {
                            tripPlaceRepository.deleteAll(tripPlaceRepository.findByItineraryOrderByVisitOrder(itinerary));
                        });
                        itineraryRepository.deleteAll(itineraryRepository.findByTripOrderByDay(trip));
                    });
                    tripRepository.deleteAll(tripRepository.findByUserOrderByCreatedAtDesc(user));
                    savedPlaceRepository.deleteAll(savedPlaceRepository.findByUserOrderByCreatedAtDescIdDesc(user));
                    processingJobRepository.deleteAll(processingJobRepository.findByUserOrderByCreatedAtDescIdDesc(user));
                    userRepository.delete(user);
                });
    }

    private User newUser() {
        return userRepository.findByProviderAndProviderUserId("google", PROVIDER_USER_ID)
                .orElseGet(() -> userRepository.save(new User("google", PROVIDER_USER_ID, "트립유저", null)));
    }

    @Test
    void 확정된_장소들을_day별로_묶어_Trip과_Itinerary와_TripPlace를_만든다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip1", SourcePlatform.YOUTUBE));
        SavedPlace day1First = savedPlaceRepository.save(
                new SavedPlace(job, user, "1일차 첫번째", "부산", "cafe", 35.1, 129.0, 1, 1));
        SavedPlace day1Second = savedPlaceRepository.save(
                new SavedPlace(job, user, "1일차 두번째", "부산", "restaurant", 35.2, 129.1, 1, 2));
        SavedPlace day2First = savedPlaceRepository.save(
                new SavedPlace(job, user, "2일차 첫번째", "부산", "attraction", 35.3, 129.2, 2, 1));
        SavedPlace unassigned = savedPlaceRepository.save(
                new SavedPlace(job, user, "미배정", "부산", "cafe", 35.4, 129.3, null, null));

        Trip trip = tripService.confirmVideoPlacesIntoTrip(
                user, "부산 여행", List.of(day1First, day1Second, day2First, unassigned), null);

        assertThat(trip.getId()).isNotNull();
        assertThat(trip.getTitle()).isEqualTo("부산 여행");
        assertThat(trip.getUser().getId()).isEqualTo(user.getId());

        List<Itinerary> itineraries = itineraryRepository.findByTripOrderByDay(trip);
        assertThat(itineraries).hasSize(2);
        assertThat(itineraries.get(0).getDay()).isEqualTo(1);
        assertThat(itineraries.get(1).getDay()).isEqualTo(2);

        List<TripPlace> day1Places = tripPlaceRepository.findByItineraryOrderByVisitOrder(itineraries.get(0));
        assertThat(day1Places).hasSize(2);
        assertThat(day1Places.get(0).getPlaceName()).isEqualTo("1일차 첫번째");
        assertThat(day1Places.get(0).getVisitOrder()).isEqualTo(1);
        assertThat(day1Places.get(0).getSource()).isEqualTo(PlaceSource.VIDEO);
        assertThat(day1Places.get(0).getSavedPlaceId()).isEqualTo(day1First.getId());
        assertThat(day1Places.get(1).getPlaceName()).isEqualTo("1일차 두번째");

        List<TripPlace> day2Places = tripPlaceRepository.findByItineraryOrderByVisitOrder(itineraries.get(1));
        assertThat(day2Places).hasSize(1);
        assertThat(day2Places.get(0).getPlaceName()).isEqualTo("2일차 첫번째");
    }

    @Test
    void 영상_순서가_없는_장소도_같은_날_순서_값이_겹치지_않게_차례대로_담는다() {
        // 순서 없는 장소에 0을 줘서 둘 이상이면 같은 값이 됐다(T104).
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip-order", SourcePlatform.YOUTUBE));
        SavedPlace second = savedPlaceRepository.save(
                new SavedPlace(job, user, "두번째", "부산", "cafe", 35.1, 129.0, 1, 2));
        SavedPlace noOrderA = savedPlaceRepository.save(
                new SavedPlace(job, user, "순서없음A", "부산", "cafe", 35.2, 129.1, 1, null));
        SavedPlace first = savedPlaceRepository.save(
                new SavedPlace(job, user, "첫번째", "부산", "cafe", 35.3, 129.2, 1, 1));
        SavedPlace noOrderB = savedPlaceRepository.save(
                new SavedPlace(job, user, "순서없음B", "부산", "cafe", 35.4, 129.3, 1, null));

        Trip trip = tripService.confirmVideoPlacesIntoTrip(
                user, "부산 여행", List.of(second, noOrderA, first, noOrderB), null);

        List<TripPlace> places = tripPlaceRepository.findByItineraryOrderByVisitOrder(
                itineraryRepository.findByTripOrderByDay(trip).get(0));
        assertThat(places).extracting(TripPlace::getVisitOrder).containsExactly(1, 2, 3, 4);
        assertThat(places.subList(0, 2)).extracting(TripPlace::getPlaceName).containsExactly("첫번째", "두번째");
        assertThat(places.subList(2, 4)).extracting(TripPlace::getPlaceName)
                .containsExactlyInAnyOrder("순서없음A", "순서없음B");
    }

    @Test
    void findExistingTripForSavedPlaces는_이미_확정된_Trip을_찾아낸다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip-dup", SourcePlatform.YOUTUBE));
        SavedPlace place = savedPlaceRepository.save(
                new SavedPlace(job, user, "장소", "부산", "cafe", 35.1, 129.0, 1, 1));

        assertThat(tripService.findExistingTripForSavedPlaces(user, List.of(place))).isEmpty();

        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "부산 여행", List.of(place), null);

        Optional<Trip> found = tripService.findExistingTripForSavedPlaces(user, List.of(place));
        assertThat(found).isPresent();
        assertThat(found.get().getId()).isEqualTo(trip.getId());
    }

    @Test
    void findExistingTripForVideo는_같은_영상을_다시_추출한_작업에서도_기존_여행을_찾는다() {
        User user = newUser();
        // 같은 영상을 주소 형태만 다르게 두 번 제출 — 처리 작업과 SavedPlace가 따로 생긴다.
        ProcessingJob first = processingJobRepository.save(
                new ProcessingJob(user, "https://www.youtube.com/shorts/VideoDup01", SourcePlatform.YOUTUBE));
        SavedPlace firstPlace = savedPlaceRepository.save(
                new SavedPlace(first, user, "장소", "부산", "cafe", 35.1, 129.0, 1, 1));
        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "부산 여행", List.of(firstPlace), null);

        ProcessingJob again = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/VideoDup01?si=share", SourcePlatform.YOUTUBE));
        savedPlaceRepository.save(new SavedPlace(again, user, "장소", "부산", "cafe", 35.1, 129.0, 1, 1));

        Optional<Trip> found = tripService.findExistingTripForVideo(user, again);
        assertThat(found).isPresent();
        assertThat(found.get().getId()).isEqualTo(trip.getId());
    }

    @Test
    void findExistingTripForVideo는_다른_영상이면_찾지_않는다() {
        User user = newUser();
        ProcessingJob first = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/VideoAAA01", SourcePlatform.YOUTUBE));
        SavedPlace firstPlace = savedPlaceRepository.save(
                new SavedPlace(first, user, "장소", "부산", "cafe", 35.1, 129.0, 1, 1));
        tripService.confirmVideoPlacesIntoTrip(user, "부산 여행", List.of(firstPlace), null);

        ProcessingJob other = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/VideoBBB02", SourcePlatform.YOUTUBE));

        assertThat(tripService.findExistingTripForVideo(user, other)).isEmpty();
    }

    @Test
    void findExistingTripForSavedPlaces는_빈_리스트면_아무것도_찾지_않는다() {
        assertThat(tripService.findExistingTripForSavedPlaces(newUser(), List.of())).isEmpty();
    }

    @Test
    void day가_없는_장소만_있으면_Trip은_생기지만_Itinerary는_없다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip2", SourcePlatform.YOUTUBE));
        SavedPlace unassigned = savedPlaceRepository.save(
                new SavedPlace(job, user, "미배정", "부산", "cafe", 35.4, 129.3, null, null));

        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "빈 여행", List.of(unassigned), null);

        assertThat(trip.getId()).isNotNull();
        assertThat(itineraryRepository.findByTripOrderByDay(trip)).isEmpty();
    }

    @Test
    void startDate가_있으면_각_Itinerary에_실제_날짜를_계산해서_넣는다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip3", SourcePlatform.YOUTUBE));
        SavedPlace day1 = savedPlaceRepository.save(
                new SavedPlace(job, user, "1일차", "부산", "cafe", 35.1, 129.0, 1, 1));
        SavedPlace day3 = savedPlaceRepository.save(
                new SavedPlace(job, user, "3일차", "부산", "cafe", 35.2, 129.1, 3, 1));

        LocalDate startDate = LocalDate.of(2026, 10, 1);
        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "날짜있는 여행", List.of(day1, day3), startDate);

        assertThat(trip.getStartDate()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(trip.getEndDate()).isEqualTo(LocalDate.of(2026, 10, 3));

        List<Itinerary> itineraries = itineraryRepository.findByTripOrderByDay(trip);
        assertThat(itineraries).hasSize(2);
        assertThat(itineraries.get(0).getDate()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(itineraries.get(1).getDate()).isEqualTo(LocalDate.of(2026, 10, 3));
    }

    @Test
    void createTrip은_기간만큼_Itinerary를_자동_생성한다() {
        User user = newUser();

        Trip trip = tripService.createTrip(
                user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 3));

        List<Itinerary> itineraries = itineraryRepository.findByTripOrderByDay(trip);
        assertThat(itineraries).hasSize(3);
        assertThat(itineraries.get(0).getDay()).isEqualTo(1);
        assertThat(itineraries.get(0).getDate()).isEqualTo(LocalDate.of(2026, 11, 1));
        assertThat(itineraries.get(2).getDay()).isEqualTo(3);
        assertThat(itineraries.get(2).getDate()).isEqualTo(LocalDate.of(2026, 11, 3));
    }

    @Test
    void addPlaceToDay는_googlePlaceId로_찾은_장소를_해당_일차_끝에_추가한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place(
                "trip-place-test-donsadon", "돈사돈", "음식점 > 한식", 4.3, 500, null, 33.4, 126.5, "제주 노형동"));

        TripPlace created = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-donsadon").orElseThrow();

        assertThat(created.getPlaceName()).isEqualTo("돈사돈");
        assertThat(created.getSource()).isEqualTo(PlaceSource.NORMAL);
        assertThat(created.getVisitOrder()).isEqualTo(1);
        assertThat(created.getSavedPlaceId()).isNull();
        assertThat(created.getGooglePlaceId()).isEqualTo("trip-place-test-donsadon");
    }

    @Test
    void addPlaceToDay는_같은_날에_이미_있는_장소면_막는다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-dup-same", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-same").orElseThrow();

        assertThatThrownBy(() -> tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-same", false, true))
                .isInstanceOfSatisfying(TripService.DuplicateTripPlaceException.class, e -> {
                    assertThat(e.sameDay()).isTrue();
                    assertThat(e.day()).isEqualTo(1);
                    assertThat(e.placeName()).isEqualTo("돈사돈");
                });
        assertThat(tripPlaceRepository.findByItinerary_Trip(trip)).hasSize(1);
    }

    @Test
    void addPlaceToDay는_다른_날에_있으면_알리고_확인하면_담는다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2));
        placeRepository.save(new Place("trip-place-test-dup-other", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-other").orElseThrow();

        assertThatThrownBy(() -> tripService.addPlaceToDay(user, trip.getId(), 2, "trip-place-test-dup-other"))
                .isInstanceOfSatisfying(TripService.DuplicateTripPlaceException.class, e -> {
                    assertThat(e.sameDay()).isFalse();
                    assertThat(e.day()).isEqualTo(1);
                });

        TripPlace again = tripService.addPlaceToDay(user, trip.getId(), 2, "trip-place-test-dup-other", false, true).orElseThrow();
        assertThat(again.getItinerary().getDay()).isEqualTo(2);
    }

    @Test
    void addVideoPlaceToDay는_같은_날에_같은_영상_장소가_있으면_막는다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip-dup-video", SourcePlatform.YOUTUBE));
        SavedPlace museum = savedPlaceRepository.save(
                new SavedPlace(job, user, "삼각산금암미술관", "서울", "attraction", 37.6416, 126.9412, 1, 1));
        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "서울 당일치기", List.of(museum), null);

        assertThatThrownBy(() -> tripService.addVideoPlaceToDay(user, trip.getId(), 1, museum.getId()))
                .isInstanceOfSatisfying(TripService.DuplicateTripPlaceException.class, e -> assertThat(e.sameDay()).isTrue());
        assertThat(tripPlaceRepository.findByItinerary_Trip(trip)).hasSize(1);
    }

    @Test
    void 영상_장소와_검색_장소도_이름이_같고_가까우면_같은_장소로_본다() {
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip-dup-cross", SourcePlatform.YOUTUBE));
        SavedPlace museum = savedPlaceRepository.save(
                new SavedPlace(job, user, "삼각산금암미술관", "서울", "attraction", 37.6416, 126.9412, 1, 1));
        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "서울 당일치기", List.of(museum), null);
        // 구글 결과는 좌표가 조금 다르고 이름 띄어쓰기도 다를 수 있다.
        placeRepository.save(new Place("trip-place-test-dup-cross", "삼각산 금암미술관", null, null, null, null, 37.6420, 126.9415, null));

        assertThatThrownBy(() -> tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-cross"))
                .isInstanceOf(TripService.DuplicateTripPlaceException.class);
    }

    @Test
    void 구글_이름에_앞말이_붙어도_가까우면_같은_장소로_보고_안쪽_시설은_다른_장소로_본다() {
        // 2026-10-22 QA: 영상의 "진관사"를 검색하면 구글은 "대한불교조계종 진관사"로 준다. 바로 옆 "진관사 연지원"은 절 안 찻집.
        User user = newUser();
        ProcessingJob job = processingJobRepository.save(
                new ProcessingJob(user, "https://youtu.be/trip-dup-prefix", SourcePlatform.YOUTUBE));
        SavedPlace temple = savedPlaceRepository.save(
                new SavedPlace(job, user, "진관사", "서울", "attraction", 37.63804, 126.94689, 1, 1));
        Trip trip = tripService.confirmVideoPlacesIntoTrip(user, "서울 당일치기", List.of(temple), null);
        placeRepository.save(new Place("trip-place-test-dup-prefix", "대한불교조계종 진관사", null, null, null, null, 37.63839, 126.94641, null));
        placeRepository.save(new Place("trip-place-test-dup-inner", "진관사 연지원", null, null, null, null, 37.63838, 126.94614, null));
        placeRepository.save(new Place("trip-place-test-dup-joined", "작은진관사", null, null, null, null, 37.63840, 126.94620, null));

        assertThatThrownBy(() -> tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-prefix"))
                .isInstanceOf(TripService.DuplicateTripPlaceException.class);
        assertThat(tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-inner")).isPresent();
        assertThat(tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dup-joined")).isPresent(); // 붙여 쓴 건 다른 이름
    }

    @Test
    void 이름이_같아도_멀리_떨어진_지점은_다른_장소로_본다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "서울 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-branch-a", "스타벅스", null, null, null, null, 37.5000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-branch-b", "스타벅스", null, null, null, null, 37.5100, 127.0000, null));
        tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-branch-a").orElseThrow();

        assertThat(tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-branch-b")).isPresent();
    }

    @Test
    void addPlaceToDay는_존재하지_않는_googlePlaceId면_아무것도_만들지_않는다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));

        Optional<TripPlace> result = tripService.addPlaceToDay(user, trip.getId(), 1, "존재하지-않는-id");

        assertThat(result).isEmpty();
    }

    @Test
    void addPlaceToDay는_다른_사용자_소유_여행은_거부한다() {
        User owner = newUser();
        Trip trip = tripService.createTrip(owner, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-ownership", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        User stranger = userRepository.save(new User("google", "trip-service-integration-stranger-2", "다른유저", null));

        try {
            org.assertj.core.api.Assertions.assertThatExceptionOfType(
                    org.springframework.web.server.ResponseStatusException.class)
                    .isThrownBy(() -> tripService.addPlaceToDay(stranger, trip.getId(), 1, "trip-place-test-ownership"))
                    .satisfies(error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        } finally {
            userRepository.delete(stranger);
        }
    }

    @Test
    void addPlaceToDay는_TRIP_PLACE_ADDED_신호를_기록한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        Place place = placeRepository.save(new Place(
                "trip-place-test-signal-add", "돈사돈", "음식점 > 한식", 4.3, 500, null, 33.4, 126.5, "제주 노형동"));

        tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-signal-add").orElseThrow();

        List<UserPreferenceSignal> signals = userPreferenceSignalRepository.findAll().stream()
                .filter(s -> s.getUser().getId().equals(user.getId()))
                .toList();
        assertThat(signals).hasSize(1);
        assertThat(signals.get(0).getSignalType()).isEqualTo(SignalType.TRIP_PLACE_ADDED);
        assertThat(signals.get(0).getPlace().getId()).isEqualTo(place.getId());
    }

    @Test
    void replacePlace는_ALTERNATIVE_REPLACED_신호를_기록한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place(
                "trip-place-test-signal-replace-old", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        Place newPlace = placeRepository.save(new Place(
                "trip-place-test-signal-replace-new", "흑돼지거리", null, null, null, null, 33.5, 126.6, null));
        TripPlace original =
                tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-signal-replace-old").orElseThrow();

        tripService.replacePlace(user, original.getId(), "trip-place-test-signal-replace-new").orElseThrow();

        List<UserPreferenceSignal> signals = userPreferenceSignalRepository.findAll().stream()
                .filter(s -> s.getUser().getId().equals(user.getId()))
                .toList();
        assertThat(signals).extracting(UserPreferenceSignal::getSignalType)
                .contains(SignalType.ALTERNATIVE_REPLACED);
        UserPreferenceSignal replaceSignal = signals.stream()
                .filter(s -> s.getSignalType() == SignalType.ALTERNATIVE_REPLACED)
                .findFirst().orElseThrow();
        assertThat(replaceSignal.getPlace().getId()).isEqualTo(newPlace.getId());
    }

    @Test
    void insertPlaceAfter는_GAP_INSERTED_신호를_기록한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place(
                "trip-place-test-signal-insert-after", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        Place inserted = placeRepository.save(new Place(
                "trip-place-test-signal-insert-new", "흑돼지거리", null, null, null, null, 33.5, 126.6, null));
        TripPlace after =
                tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-signal-insert-after").orElseThrow();

        tripService.insertPlaceAfter(user, after.getId(), "trip-place-test-signal-insert-new").orElseThrow();

        List<UserPreferenceSignal> signals = userPreferenceSignalRepository.findAll().stream()
                .filter(s -> s.getUser().getId().equals(user.getId()))
                .toList();
        UserPreferenceSignal insertSignal = signals.stream()
                .filter(s -> s.getSignalType() == SignalType.GAP_INSERTED)
                .findFirst().orElseThrow();
        assertThat(insertSignal.getPlace().getId()).isEqualTo(inserted.getId());
    }

    @Test
    void resolveDetailsPlace는_이름검색으로_처음_매칭될때_VIDEO_PLACE_MATCHED_신호를_기록한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        Itinerary itinerary = itineraryRepository.findByTripAndDay(trip, 1).orElseThrow();
        TripPlace videoPlace = tripPlaceRepository.save(new TripPlace(
                itinerary, "우도땅콩아이스크림", "제주", "cafe",
                33.5, 126.9, null, "제주 우도", 1, PlaceSource.VIDEO, 42L));

        var raw = new GooglePlacesNearbySearchResponse.Place(
                "trip-place-test-signal-video-match",
                new GooglePlacesNearbySearchResponse.Place.DisplayName("우도땅콩아이스크림"),
                List.of("cafe"), 4.4, 300, null,
                new GooglePlacesNearbySearchResponse.Place.Location(33.5, 126.9), "제주 우도");
        when(googlePlacesApiClient.searchText("제주 우도땅콩아이스크림")) // 지역을 붙여 검색한다(#101)
                .thenReturn(new GooglePlacesNearbySearchResponse(List.of(raw)));

        Place resolved = tripService.resolveDetailsPlace(user, videoPlace.getId()).orElseThrow();

        assertThat(resolved.getGooglePlaceId()).isEqualTo("trip-place-test-signal-video-match");
        TripPlace afterRead = tripPlaceRepository.findById(videoPlace.getId()).orElseThrow();
        assertThat(afterRead.getGooglePlaceId()).isEqualTo(resolved.getGooglePlaceId());
        assertThat(afterRead.getVersion()).isEqualTo(videoPlace.getVersion());
        assertThat(tripRepository.findById(trip.getId()).orElseThrow().getVersion()).isEqualTo(trip.getVersion());
        List<UserPreferenceSignal> signals = userPreferenceSignalRepository.findAll().stream()
                .filter(s -> s.getUser().getId().equals(user.getId()))
                .toList();
        assertThat(signals).hasSize(1);
        assertThat(signals.get(0).getSignalType()).isEqualTo(SignalType.VIDEO_PLACE_MATCHED);
        assertThat(signals.get(0).getPlace().getGooglePlaceId()).isEqualTo("trip-place-test-signal-video-match");
    }

    @Test
    void 상세_조회_전에_장소를_읽은_편집도_카탈로그_연결과_메모를_함께_보존한다() {
        User user = newUser();
        LocalDate date = LocalDate.of(2026, 11, 1);
        Trip trip = tripService.createTrip(user, "제주", date, date);
        Itinerary day = itineraryRepository.findByTripAndDay(trip, 1).orElseThrow();
        TripPlace place = tripPlaceRepository.save(new TripPlace(day, "섬카페", "제주", "cafe",
                33.5, 126.9, null, null, 1, PlaceSource.VIDEO, 42L));
        String googleId = "concurrent-metadata";
        when(googlePlacesApiClient.searchText("제주 섬카페")).thenReturn(new GooglePlacesNearbySearchResponse(
                List.of(rawPlace(googleId, "섬카페", 33.5, 126.9, "제주"))));

        TransactionTemplate reader = new TransactionTemplate(transactionManager);
        reader.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(transactionManager).executeWithoutResult(edit -> {
            TripPlace opened = tripPlaceRepository.findById(place.getId()).orElseThrow();
            assertThat(opened.getGooglePlaceId()).isNull();
            reader.executeWithoutResult(detail ->
                    assertThat(tripService.resolveDetailsPlace(user, place.getId())).isPresent());
            tripService.updateDetails(user, opened.getId(), null, null, null, "오후 방문").orElseThrow();
        });

        TripPlace saved = tripPlaceRepository.findById(place.getId()).orElseThrow();
        assertThat(saved.getGooglePlaceId()).isEqualTo(googleId);
        assertThat(saved.getMemo()).isEqualTo("오후 방문");
        assertThat(saved.getVersion()).isEqualTo(place.getVersion() + 1);
    }

    private static GooglePlacesNearbySearchResponse.Place rawPlace(String id, String name, double lat, double lng, String address) {
        return new GooglePlacesNearbySearchResponse.Place(
                id, new GooglePlacesNearbySearchResponse.Place.DisplayName(name),
                List.of("amusement_park"), 4.0, 100, null,
                new GooglePlacesNearbySearchResponse.Place.Location(lat, lng), address);
    }

    @Test
    void resolveDetailsPlace는_같은_이름의_다른_지역_결과만_있으면_연결하지_않는다() {
        // 개발 DB에서 김해 "가야랜드"가 파주 가야랜드(341km)로 연결됐던 상황(#101).
        User user = newUser();
        Trip trip = tripService.createTrip(user, "김해 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        Itinerary itinerary = itineraryRepository.findByTripAndDay(trip, 1).orElseThrow();
        TripPlace gimhae = tripPlaceRepository.save(new TripPlace(
                itinerary, "가야랜드", "김해", "attraction",
                35.2605, 128.9020, null, "경남 김해시 삼방동", 1, PlaceSource.VIDEO, 43L));
        when(googlePlacesApiClient.searchText("김해 가야랜드")).thenReturn(new GooglePlacesNearbySearchResponse(List.of(
                rawPlace("match-test-paju", "가야랜드", 37.8514, 126.8566, "경기도 파주시 법원읍"))));

        Optional<Place> resolved = tripService.resolveDetailsPlace(user, gimhae.getId());

        assertThat(resolved).isEmpty();
        assertThat(tripPlaceRepository.findById(gimhae.getId()).orElseThrow().getGooglePlaceId()).isNull();
    }

    @Test
    void resolveDetailsPlace는_검색_1등이_멀면_근처의_다음_결과를_연결한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "김해 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        Itinerary itinerary = itineraryRepository.findByTripAndDay(trip, 1).orElseThrow();
        TripPlace gimhae = tripPlaceRepository.save(new TripPlace(
                itinerary, "가야랜드", "김해", "attraction",
                35.2605, 128.9020, null, "경남 김해시 삼방동", 1, PlaceSource.VIDEO, 44L));
        when(googlePlacesApiClient.searchText("김해 가야랜드")).thenReturn(new GooglePlacesNearbySearchResponse(List.of(
                rawPlace("match-test-paju-2", "가야랜드", 37.8514, 126.8566, "경기도 파주시 법원읍"),
                rawPlace("match-test-gimhae", "가야랜드 엔젤파크", 35.2612, 128.9014, "경상남도 김해시 인제로 368"))));

        Place resolved = tripService.resolveDetailsPlace(user, gimhae.getId()).orElseThrow();

        assertThat(resolved.getGooglePlaceId()).isEqualTo("match-test-gimhae");
    }

    @Test
    void removePlace는_소유자_확인_후_삭제한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-remove", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-remove").orElseThrow();

        boolean removed = tripService.removePlace(user, place.getId());

        assertThat(removed).isTrue();
        assertThat(tripPlaceRepository.findById(place.getId())).isEmpty();
    }

    @Test
    void reorderPlace는_이웃과_순서를_맞바꾼다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-first", "첫번째", null, null, null, null, 33.4, 126.5, null));
        placeRepository.save(new Place("trip-place-test-second", "두번째", null, null, null, null, 33.5, 126.6, null));
        TripPlace first = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-first").orElseThrow();
        TripPlace second = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-second").orElseThrow();

        tripService.reorderPlace(user, first.getId(), "DOWN");

        TripPlace reloadedFirst = tripPlaceRepository.findById(first.getId()).orElseThrow();
        TripPlace reloadedSecond = tripPlaceRepository.findById(second.getId()).orElseThrow();
        assertThat(reloadedFirst.getVisitOrder()).isEqualTo(2);
        assertThat(reloadedSecond.getVisitOrder()).isEqualTo(1);
    }

    @Test
    void reorderPlace로_순서가_바뀌면_방문_시간을_새_순서대로_다시_매긴다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-retime-a", "아침", null, null, null, null, 33.4000, 126.5000, null));
        placeRepository.save(new Place("trip-place-test-retime-b", "점심", null, null, null, null, 33.4010, 126.5010, null));
        TripPlace morning = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-retime-a").orElseThrow();
        TripPlace lunch = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-retime-b").orElseThrow();
        tripService.updateDetails(user, morning.getId(), LocalTime.of(9, 0), LocalTime.of(10, 30), null, null);
        tripService.updateDetails(user, lunch.getId(), LocalTime.of(12, 0), LocalTime.of(13, 0), null, null);

        tripService.reorderPlace(user, morning.getId(), "DOWN");

        TripPlace reloadedLunch = tripPlaceRepository.findById(lunch.getId()).orElseThrow();
        TripPlace reloadedMorning = tripPlaceRepository.findById(morning.getId()).orElseThrow();
        assertThat(reloadedLunch.getVisitStartTime()).isEqualTo(LocalTime.of(9, 0));
        assertThat(reloadedLunch.getVisitEndTime()).isEqualTo(LocalTime.of(10, 0));
        assertThat(reloadedMorning.getVisitStartTime()).isEqualTo(LocalTime.of(10, 10));
        assertThat(reloadedMorning.getVisitEndTime()).isEqualTo(LocalTime.of(11, 40));
    }

    @Test
    void optimizeRoute는_식당을_원래_자리에_둔다() {
        // 점심 식당이 동선 최적화 뒤 09:00 첫 순서가 됐다(2026-10-13 PWA QA 2회차, #179)
        User user = newUser();
        Trip trip = tripService.createTrip(user, "서울 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-keep-a", "멀리", "attraction", null, null, null, 37.6000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-keep-r", "점심", "restaurant", null, null, null, 37.5500, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-keep-b", "가까이", "attraction", null, null, null, 37.5000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-keep-c", "더가까이", "attraction", null, null, null, 37.5010, 127.0000, null));
        Long lunchId = null;
        for (String id : List.of("trip-place-test-keep-a", "trip-place-test-keep-r", "trip-place-test-keep-b", "trip-place-test-keep-c")) {
            TripPlace p = tripService.addPlaceToDay(user, trip.getId(), 1, id).orElseThrow();
            if (id.endsWith("-r")) {
                lunchId = p.getId();
            }
        }

        List<TripPlace> optimized = tripService.optimizeRoute(user, trip.getId(), 1).orElseThrow();

        assertThat(optimized.get(1).getId()).isEqualTo(lunchId);
        assertThat(tripPlaceRepository.findById(lunchId).orElseThrow().getVisitOrder()).isEqualTo(2);
    }

    @Test
    void optimizeRoute_뒤_방문_시간이_순서대로_늘어난다() {
        // 동선 최적화 뒤 1번 12:10, 2번 09:00처럼 시간이 거꾸로 보였다(2026-10-13 PWA QA)
        User user = newUser();
        Trip trip = tripService.createTrip(user, "서울 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-opt-a", "가", null, null, null, null, 37.5000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-opt-b", "나", null, null, null, null, 37.6000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-opt-c", "다", null, null, null, null, 37.5010, 127.0000, null));
        String[] ids = {"trip-place-test-opt-a", "trip-place-test-opt-b", "trip-place-test-opt-c"};
        LocalTime[] starts = {LocalTime.of(9, 0), LocalTime.of(11, 0), LocalTime.of(14, 0)};
        for (int i = 0; i < ids.length; i++) {
            TripPlace p = tripService.addPlaceToDay(user, trip.getId(), 1, ids[i]).orElseThrow();
            tripService.updateDetails(user, p.getId(), starts[i], starts[i].plusHours(1), null, null);
        }

        List<TripPlace> optimized = tripService.optimizeRoute(user, trip.getId(), 1).orElseThrow();

        assertThat(optimized.get(0).getVisitStartTime()).isEqualTo(LocalTime.of(9, 0));
        for (int i = 1; i < optimized.size(); i++) {
            assertThat(optimized.get(i).getVisitStartTime()).isAfterOrEqualTo(optimized.get(i - 1).getVisitEndTime());
        }
        List<TripPlace> saved = tripPlaceRepository.findAllById(optimized.stream().map(TripPlace::getId).toList());
        assertThat(saved).allSatisfy(p -> assertThat(p.getVisitEndTime()).isAfter(p.getVisitStartTime()));
    }

    @Test
    void 빈_시간에_넣은_장소는_앞_장소가_끝난_뒤_시간이_붙는다() {
        // 빈 시간 추천으로 넣은 장소가 시간 없이 들어가 동선 다듬기 뒤 맨 끝으로 밀렸다(안드로이드 사용성 테스트 2026-11-12, #414).
        User user = newUser();
        Trip trip = tripService.createTrip(user, "서울 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-gap-a", "아침", "cafe", null, null, null, 37.5500, 126.9200, null));
        placeRepository.save(new Place("trip-place-test-gap-b", "오후", "attraction", null, null, null, 37.5510, 126.9210, null));
        placeRepository.save(new Place("trip-place-test-gap-new", "미쓰족발", "korean_restaurant", null, null, null, 37.5505, 126.9205, null));
        TripPlace a = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-gap-a").orElseThrow();
        TripPlace b = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-gap-b").orElseThrow();
        tripService.updateDetails(user, a.getId(), LocalTime.of(10, 0), LocalTime.of(11, 30), null, null);
        tripService.updateDetails(user, b.getId(), LocalTime.of(13, 0), LocalTime.of(14, 0), null, null);

        TripPlace inserted = tripService.insertPlaceAfter(user, a.getId(), "trip-place-test-gap-new").orElseThrow();

        assertThat(inserted.getVisitStartTime()).isEqualTo(LocalTime.of(11, 40));
        assertThat(inserted.getVisitEndTime()).isEqualTo(LocalTime.of(12, 40));
    }

    @Test
    void 동선_다듬기를_되돌리면_이전_순서와_시간으로_돌아간다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "서울 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-undo-a", "가", null, null, null, null, 37.5000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-undo-b", "나", null, null, null, null, 37.6000, 127.0000, null));
        placeRepository.save(new Place("trip-place-test-undo-c", "다", null, null, null, null, 37.5010, 127.0000, null));
        List<TripService.ScheduleEntry> before = new java.util.ArrayList<>();
        LocalTime[] starts = {LocalTime.of(9, 0), LocalTime.of(11, 0), null};
        String[] ids = {"trip-place-test-undo-a", "trip-place-test-undo-b", "trip-place-test-undo-c"};
        for (int i = 0; i < ids.length; i++) {
            TripPlace p = tripService.addPlaceToDay(user, trip.getId(), 1, ids[i]).orElseThrow();
            if (starts[i] != null) {
                tripService.updateDetails(user, p.getId(), starts[i], starts[i].plusHours(1), null, null);
            }
            before.add(new TripService.ScheduleEntry(p.getId(), starts[i], starts[i] == null ? null : starts[i].plusHours(1)));
        }
        tripService.optimizeRoute(user, trip.getId(), 1).orElseThrow();

        List<TripPlace> restored = tripService.restoreDay(user, trip.getId(), 1, before).orElseThrow();

        assertThat(restored).extracting(TripPlace::getId).containsExactlyElementsOf(before.stream().map(TripService.ScheduleEntry::id).toList());
        TripPlace third = tripPlaceRepository.findById(before.get(2).id()).orElseThrow();
        assertThat(third.getVisitOrder()).isEqualTo(3);
        assertThat(third.getVisitStartTime()).isNull();
        assertThat(tripPlaceRepository.findById(before.get(1).id()).orElseThrow().getVisitStartTime()).isEqualTo(LocalTime.of(11, 0));
        // 목록이 달라졌으면(장소 수가 다름) 되돌리지 않는다.
        assertThat(tripService.restoreDay(user, trip.getId(), 1, before.subList(0, 2))).isEmpty();
    }

    @Test
    void 여행_날짜를_바꾸면_예전_날짜의_비_알림을_지운다() {
        // 예전 날짜 기준으로 만든 비 알림은 날짜가 바뀌면 틀린 안내가 된다(#181)
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2));
        placeRepository.save(new Place("trip-place-test-dates-rain", "해수욕장", null, null, null, null, 33.4, 126.5, null));
        TripPlace beach = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-dates-rain").orElseThrow();
        Notification notification = rainNotificationFor(user, beach);

        Trip updated = tripService.setDates(user, trip.getId(), LocalDate.of(2026, 12, 24)).orElseThrow();

        assertThat(updated.getStartDate()).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(updated.getEndDate()).isEqualTo(LocalDate.of(2026, 12, 25));
        assertThat(notificationRepository.findById(notification.getId())).isEmpty();
    }

    private Notification rainNotificationFor(User user, TripPlace place) {
        return notificationRepository.save(new Notification(
                user, place.getItinerary(), "비 소식이 있어요", "근처 실내 대안을 확인해보세요.", 0.8, place.getId()));
    }

    @Test
    void replacePlace는_그_장소를_가리키는_비_알림을_읽음_처리한다() {
        // 배너로 대안을 골라 교체했는데도 "OO 근처 실내 대안을 확인해보세요"가 계속 뜨면 안 된다(#41).
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-notif-replace-old", "해수욕장", null, null, null, null, 33.4, 126.5, null));
        placeRepository.save(new Place("trip-place-test-notif-replace-new", "박물관", null, null, null, null, 33.5, 126.6, null));
        TripPlace original =
                tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-notif-replace-old").orElseThrow();
        Notification notification = rainNotificationFor(user, original);

        tripService.replacePlace(user, original.getId(), "trip-place-test-notif-replace-new").orElseThrow();

        assertThat(notificationRepository.findById(notification.getId()).orElseThrow().isRead()).isTrue();
    }

    @Test
    void removePlace는_그_장소를_가리키는_비_알림을_지운다() {
        // 지운 장소를 가리키는 배너를 누르면 대안 찾기가 404가 됐다(#41). 알림을 지워야 그 일차의
        // 남은 실외 장소를 다음 날씨 검사에서 다시 판단할 수 있다(일차당 알림 1개).
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-notif-remove", "해수욕장", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-notif-remove").orElseThrow();
        Notification notification = rainNotificationFor(user, place);

        boolean removed = tripService.removePlace(user, place.getId());

        assertThat(removed).isTrue();
        assertThat(notificationRepository.findById(notification.getId())).isEmpty();
    }

    @Test
    void deleteTrip이_중간에_실패하면_아무것도_지우지_않는다() {
        // 트랜잭션이 없으면 일정 장소만 지워진 반쪽짜리 여행이 남았다(#41).
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-delete-rollback", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-delete-rollback").orElseThrow();
        doThrow(new IllegalStateException("DB 오류 흉내")).when(tripReplanJobRepository).findByTrip(any());
        // 한 문장으로 지우는 경로(ADR 0082)에서도 알림·장소·일차를 지운 뒤 실패하게 한다.
        doThrow(new IllegalStateException("DB 오류 흉내")).when(tripReplanJobRepository).deleteAllOfTrip(any());

        assertThatThrownBy(() -> tripService.deleteTrip(user, trip.getId())).isInstanceOf(IllegalStateException.class);

        assertThat(tripRepository.findById(trip.getId())).isPresent();
        assertThat(tripPlaceRepository.findById(place.getId())).isPresent();
        assertThat(itineraryRepository.findByTripOrderByDay(trip)).hasSize(1);
    }

    @Test
    void deleteTrip은_딸린_Itinerary와_TripPlace까지_전부_지운다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-delete", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-delete").orElseThrow();

        boolean deleted = tripService.deleteTrip(user, trip.getId());

        assertThat(deleted).isTrue();
        assertThat(tripRepository.findById(trip.getId())).isEmpty();
        assertThat(tripPlaceRepository.findById(place.getId())).isEmpty();
        assertThat(itineraryRepository.findByTripOrderByDay(trip)).isEmpty();
    }

    @Test
    void deleteTrip은_일정_재구성_작업_기록이_있어도_삭제된다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        TripReplanJob replanJob = tripReplanJobRepository.save(new TripReplanJob(user, trip, false));

        boolean deleted = tripService.deleteTrip(user, trip.getId());

        assertThat(deleted).isTrue();
        assertThat(tripRepository.findById(trip.getId())).isEmpty();
        assertThat(tripReplanJobRepository.findById(replanJob.getId())).isEmpty();
    }

    @Test
    void updateDetails는_보낸_필드만_부분적으로_갱신한다() {
        User user = newUser();
        Trip trip = tripService.createTrip(user, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-details", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(user, trip.getId(), 1, "trip-place-test-details").orElseThrow();

        tripService.updateDetails(
                user, place.getId(), LocalTime.of(11, 0), LocalTime.of(12, 30), TransportMode.WALK, "고기 맛집");
        TripPlace afterFirstUpdate = tripPlaceRepository.findById(place.getId()).orElseThrow();
        assertThat(afterFirstUpdate.getVisitStartTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(afterFirstUpdate.getArrivalTransportMode()).isEqualTo(TransportMode.WALK);
        assertThat(afterFirstUpdate.getMemo()).isEqualTo("고기 맛집");

        tripService.updateDetails(user, place.getId(), null, null, TransportMode.CAR, null);
        TripPlace afterSecondUpdate = tripPlaceRepository.findById(place.getId()).orElseThrow();
        assertThat(afterSecondUpdate.getVisitStartTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(afterSecondUpdate.getArrivalTransportMode()).isEqualTo(TransportMode.CAR);
        assertThat(afterSecondUpdate.getMemo()).isEqualTo("고기 맛집");
    }

    @Test
    void updateDetails는_다른_사용자_소유_장소는_거부한다() {
        User owner = newUser();
        Trip trip = tripService.createTrip(owner, "제주 여행", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        placeRepository.save(new Place("trip-place-test-owner-check", "돈사돈", null, null, null, null, 33.4, 126.5, null));
        TripPlace place = tripService.addPlaceToDay(owner, trip.getId(), 1, "trip-place-test-owner-check").orElseThrow();
        User stranger = userRepository.save(new User("google", "trip-service-integration-stranger", "다른유저", null));

        try {
            org.assertj.core.api.Assertions.assertThatExceptionOfType(
                    org.springframework.web.server.ResponseStatusException.class)
                    .isThrownBy(() -> tripService.updateDetails(stranger, place.getId(), null, null, TransportMode.WALK, null))
                    .satisfies(error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        } finally {
            userRepository.delete(stranger);
        }
    }
}

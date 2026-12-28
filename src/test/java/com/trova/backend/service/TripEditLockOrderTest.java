package com.trova.backend.service;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.support.Cleanups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/**
 * 편집이 여행 행을 가장 먼저 잠그는지(T104). 여행 삭제는 lockForDelete로 여행 행을 먼저 잡으므로 편집도 장소 행보다 여행 행을
 * 먼저 잡아야 PostgreSQL에서 교착이 나지 않는다. 편집이 여행 행을 처음 잡는 곳은 변경 기록(changes.record)의 trip_activity
 * 추가다. 그래서 기록하는 순간 같은 트랜잭션에서 장소 변경이 아직 DB에 나가지 않았어야 한다.
 */
@SpringBootTest
class TripEditLockOrderTest {

    @Autowired private TripService tripService;
    @Autowired private UserRepository userRepository;
    @Autowired private TripRepository tripRepository;
    @Autowired private ItineraryRepository itineraryRepository;
    @Autowired private TripPlaceRepository tripPlaceRepository;
    @Autowired private PlaceRepository placeRepository;
    @Autowired private JdbcTemplate jdbc;

    @MockitoSpyBean private TripChanges tripChanges;
    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;

    private final Cleanups cleanups = new Cleanups();

    @AfterEach
    void cleanUp() {
        cleanups.runAll();
    }

    @Test
    void 장소_끼워_넣기는_형제_장소를_DB에_내보내기_전에_변경을_기록한다() {
        User owner = userRepository.save(new User("google", "lock-order-owner", "주인", null));
        LocalDate start = LocalDate.of(2027, 3, 1);
        Trip trip = tripRepository.save(new Trip(owner, "부산 여행", start, start));
        Itinerary day = itineraryRepository.save(new Itinerary(trip, 1, start));
        List<TripPlace> places = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            places.add(tripPlaceRepository.save(new TripPlace(day, "장소" + i, "부산", "cafe",
                    35.1 + i * 0.01, 129.0 + i * 0.01, null, "부산", i, PlaceSource.NORMAL, null)));
        }
        Place inserted = placeRepository.save(new Place("lock-order-new", "새 장소", "cafe", 4.5, 10, null,
                35.2, 129.2, "부산"));
        cleanups.add(() -> {
            if (tripRepository.existsById(trip.getId())) tripService.deleteTrip(owner, trip.getId());
            jdbc.update("delete from user_preference_signals where user_id=?", owner.getId());
            placeRepository.deleteById(inserted.getId());
            userRepository.delete(owner);
        });

        // 운영의 임베딩 확인은 저장소의 네이티브 조회라 실행 전에 영속성 컨텍스트를 모두 내보낸다. 시험에서도 같은 일을 하게 한다.
        doAnswer(invocation -> {
            tripPlaceRepository.flush();
            return null;
        }).when(placeEmbeddingService).ensureEmbeddings(anyList());
        AtomicReference<List<Integer>> ordersAtRecord = new AtomicReference<>();
        doAnswer(invocation -> {
            // 같은 트랜잭션의 연결로 읽으므로 이미 내보낸 장소 변경이 있으면 보인다.
            ordersAtRecord.set(jdbc.queryForList(
                    "select visit_order from trip_places where itinerary_id=? order by id", Integer.class, day.getId()));
            return invocation.callRealMethod();
        }).when(tripChanges).record(any(Trip.class), any(User.class), eq("PLACE_INSERTED"), anyString());

        tripService.insertPlaceAfter(owner, places.get(0).getId(), "lock-order-new").orElseThrow();

        assertThat(ordersAtRecord.get()).as("기록하는 순간의 장소 순서 값").containsExactly(1, 2, 3);
        assertThat(jdbc.queryForList("select visit_order from trip_places where itinerary_id=? order by visit_order",
                Integer.class, day.getId())).containsExactly(1, 2, 3, 4);
    }

    @Test
    void 장소_담기는_다시_매긴_형제_장소를_DB에_내보내기_전에_변경을_기록한다() {
        Fixture f = fixture("lock-order-add");
        // 장소를 지운 뒤처럼 순서 값에 빈자리를 둔다. 담기가 다시 매기면 3이 2가 된다(T105).
        jdbc.update("update trip_places set visit_order=3 where id=?", f.places().get(1).getId());
        jdbc.update("update trip_places set visit_order=5 where id=?", f.places().get(2).getId());
        flushLikeEmbeddingLookup();
        AtomicReference<List<Integer>> ordersAtRecord = new AtomicReference<>();
        doAnswer(invocation -> {
            ordersAtRecord.set(jdbc.queryForList(
                    "select visit_order from trip_places where itinerary_id=? order by id", Integer.class, f.day().getId()));
            return invocation.callRealMethod();
        }).when(tripChanges).record(any(Trip.class), any(User.class), eq("PLACE_ADDED"), anyString());

        tripService.addPlaceToDay(f.owner(), f.trip().getId(), 1, f.catalog().get(0).getGooglePlaceId()).orElseThrow();

        assertThat(ordersAtRecord.get()).as("기록하는 순간의 장소 순서 값").containsExactly(1, 3, 5);
        assertThat(jdbc.queryForList("select visit_order from trip_places where itinerary_id=? order by visit_order",
                Integer.class, f.day().getId())).containsExactly(1, 2, 3, 4);
    }

    @Test
    void 담기_끼워_넣기_교체는_임베딩_확인을_마친_뒤에_여행_행을_처음_잠근다() {
        Fixture f = fixture("lock-order-embed");
        // 임베딩 확인을 부르는 순간 이 트랜잭션이 이미 변경 기록을 남겼는지 본다. 남겼다면 외부 호출 동안 여행 행 잠금을 쥔다.
        List<Integer> activityAtEmbedding = new ArrayList<>();
        doAnswer(invocation -> {
            activityAtEmbedding.add(jdbc.queryForObject(
                    "select count(*) from trip_activity where trip_id=?", Integer.class, f.trip().getId()));
            tripPlaceRepository.flush();
            return null;
        }).when(placeEmbeddingService).ensureEmbeddings(anyList());

        tripService.addPlaceToDay(f.owner(), f.trip().getId(), 1, f.catalog().get(0).getGooglePlaceId()).orElseThrow();
        tripService.insertPlaceAfter(f.owner(), f.places().get(0).getId(), f.catalog().get(1).getGooglePlaceId()).orElseThrow();
        tripService.replacePlace(f.owner(), f.places().get(2).getId(), f.catalog().get(2).getGooglePlaceId()).orElseThrow();

        // 앞선 호출의 기록은 커밋돼 보이므로 0, 1, 2가 맞다. 기록 뒤에 부르면 1, 2, 3이 된다.
        assertThat(activityAtEmbedding).as("임베딩 확인 때 이미 있던 변경 기록 수").containsExactly(0, 1, 2);
        assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class,
                f.trip().getId())).isEqualTo(3);
    }

    private record Fixture(User owner, Trip trip, Itinerary day, List<TripPlace> places, List<Place> catalog) {
    }

    private Fixture fixture(String prefix) {
        User owner = userRepository.save(new User("google", prefix + "-owner", "주인", null));
        LocalDate start = LocalDate.of(2027, 3, 1);
        Trip trip = tripRepository.save(new Trip(owner, "부산 여행", start, start));
        Itinerary day = itineraryRepository.save(new Itinerary(trip, 1, start));
        List<TripPlace> places = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            places.add(tripPlaceRepository.save(new TripPlace(day, "장소" + i, "부산", "cafe",
                    35.1 + i * 0.01, 129.0 + i * 0.01, null, "부산", i, PlaceSource.NORMAL, null)));
        }
        List<Place> catalog = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            catalog.add(placeRepository.save(new Place(prefix + "-new-" + i, "새 장소 " + i, "cafe", 4.5, 10, null,
                    35.3 + i * 0.01, 129.3 + i * 0.01, "부산")));
        }
        cleanups.add(() -> {
            if (tripRepository.existsById(trip.getId())) tripService.deleteTrip(owner, trip.getId());
            jdbc.update("delete from user_preference_signals where user_id=?", owner.getId());
            catalog.forEach(place -> placeRepository.deleteById(place.getId()));
            userRepository.delete(owner);
        });
        return new Fixture(owner, trip, day, places, catalog);
    }

    // 운영의 임베딩 확인은 저장소의 네이티브 조회라 실행 전에 영속성 컨텍스트를 모두 내보낸다. 시험에서도 같은 일을 하게 한다.
    private void flushLikeEmbeddingLookup() {
        doAnswer(invocation -> {
            tripPlaceRepository.flush();
            return null;
        }).when(placeEmbeddingService).ensureEmbeddings(anyList());
    }
}

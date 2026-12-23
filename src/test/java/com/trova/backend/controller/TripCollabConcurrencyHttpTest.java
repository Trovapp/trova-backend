package com.trova.backend.controller;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.service.TripService;
import com.trova.backend.service.TripShareLinkService;
import com.trova.backend.support.Cleanups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 HTTP로 보내는 동시 요청(T103). 임의 포트에 띄운 내장 서버와 메모리 DB를 쓰고, 앱처럼 Bearer 토큰으로 인증한다.
 * MockMvc와 달리 Tomcat 스레드, 보안 필터, 동시 처리 한도(ApiAdmissionFilter)를 함께 지난다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.share-link.public-per-minute=100000")
class TripCollabConcurrencyHttpTest {

    private static final int ROUNDS = TripCollabConcurrencyTest.ROUNDS;

    @LocalServerPort private int port;
    @Autowired private JwtService jwt;
    @Autowired private UserRepository users;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private PlaceRepository places;
    @Autowired private TripShareLinkService shareLinks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TripService tripService;

    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;

    private final HttpClient client = HttpClient.newHttpClient();
    private final Cleanups cleanups = new Cleanups();

    private record Reply(int status, String body, String tripVersion) {}

    private record Crew(User owner, List<User> editors, Trip trip, Itinerary day, List<TripPlace> places) {}

    @AfterEach
    void cleanUp() {
        cleanups.runAll();
    }

    /** 판마다 만든 사용자를 지운다. 여행이 남아 있으면 주인으로 먼저 지운다. */
    private User user(String providerUserId, String nickname) {
        User user = users.save(new User("google", providerUserId, nickname, null));
        cleanups.add(() -> {
            jdbc.update("delete from user_preference_signals where user_id=?", user.getId());
            users.deleteById(user.getId());
        });
        return user;
    }

    private void catalogPlace(String googlePlaceId, String name, double lat) {
        Place place = places.save(new Place(googlePlaceId, name, "cafe", 4.0, 3, null, lat, 126.6, "제주"));
        cleanups.add(() -> {
            jdbc.update("delete from user_preference_signals where place_id=?", place.getId());
            places.deleteById(place.getId());
        });
    }

    private Crew crew(String prefix, int editorCount, int placeCount) {
        User owner = user(prefix + "-owner", "주인");
        LocalDate start = LocalDate.of(2027, 3, 1);
        Trip trip = trips.save(new Trip(owner, "제주", start, start));
        List<User> editors = new ArrayList<>();
        for (int i = 0; i < editorCount; i++) {
            User editor = user(prefix + "-e" + i, "친구" + i);
            trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
            editors.add(editor);
        }
        trip = trips.saveAndFlush(trip);
        Itinerary day = itineraries.save(new Itinerary(trip, 1, start));
        List<TripPlace> saved = new ArrayList<>();
        for (int i = 1; i <= placeCount; i++) {
            saved.add(tripPlaces.saveAndFlush(new TripPlace(day, "장소" + i, "제주", "cafe",
                    33.4 + i * 0.01, 126.5 + i * 0.01, null, "제주", i, PlaceSource.NORMAL, null)));
        }
        Long tripId = trip.getId();
        cleanups.add(() -> {
            if (trips.existsById(tripId)) tripService.deleteTrip(owner, tripId);
        });
        return new Crew(owner, editors, trip, day, saved);
    }

    private HttpRequest.Builder request(User user, String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + jwt.issue(user))
                .header("Content-Type", "application/json");
    }

    /** 모든 스레드가 준비된 뒤에 출발 신호를 놓는다(MockMvc 판과 같다). */
    private List<Reply> race(List<HttpRequest> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Reply>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            for (HttpRequest request : requests) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    // 출발 신호를 못 받고 시간이 다 돼 혼자 출발하면 경합이 아니므로 그 판은 실패로 본다.
                    if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("출발 신호를 받지 못했다");
                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    return new Reply(response.statusCode(), response.body(),
                            response.headers().firstValue("X-Trip-Version").orElse(null));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) replies.add(future.get(30, TimeUnit.SECONDS));
            return replies;
        }
    }

    private static Map<Integer, Integer> histogram(List<Reply> replies, Map<Integer, Integer> into) {
        replies.forEach(reply -> into.merge(reply.status(), 1, Integer::sum));
        return into;
    }

    @Test
    void 여섯_명이_같은_날에_동시에_장소를_담아도_순서가_이어지고_성공한_응답의_여행_버전은_서로_다르다() throws Exception {
        Map<Integer, Integer> statuses = new TreeMap<>();
        for (int round = 0; round < ROUNDS; round++) {
            Crew c = crew("hh1-" + round, 5, 2);
            List<User> actors = new ArrayList<>(c.editors());
            actors.add(c.owner());
            List<HttpRequest> requests = new ArrayList<>();
            for (int i = 0; i < actors.size(); i++) {
                String id = "hh1-" + round + "-" + i;
                catalogPlace(id, "카탈로그" + i, 33.5 + i * 0.01);
                requests.add(request(actors.get(i), "/api/trips/" + c.trip().getId() + "/days/1/places")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"googlePlaceId\":\"" + id + "\"}")).build());
            }
            List<Reply> replies = race(requests);
            histogram(replies, statuses);

            assertThat(replies).allMatch(r -> r.status() == 200 || r.status() == 409);
            List<Reply> ok = replies.stream().filter(r -> r.status() == 200).toList();
            assertThat(ok).isNotEmpty();
            Set<String> versions = new HashSet<>();
            ok.forEach(r -> versions.add(r.tripVersion()));
            assertThat(versions).hasSize(ok.size()).doesNotContainNull();
            replies.stream().filter(r -> r.status() == 409)
                    .forEach(r -> assertThat(r.body()).contains("\"code\":\"VERSION_CONFLICT\"").contains("\"latest\""));
            List<Integer> orders = jdbc.queryForList(
                    "select visit_order from trip_places where itinerary_id=? order by visit_order", Integer.class,
                    c.day().getId());
            List<Integer> expected = new ArrayList<>();
            for (int i = 1; i <= 2 + ok.size(); i++) expected.add(i);
            assertThat(orders).isEqualTo(expected);
        }
        System.out.println("[T103-http] add x6 " + statuses);
    }

    @Test
    void 같은_버전으로_동시에_예약하면_한_명만_200이고_나머지는_최신_여행을_담은_409다() throws Exception {
        Map<Integer, Integer> statuses = new TreeMap<>();
        for (int round = 0; round < ROUNDS; round++) {
            Crew c = crew("hh2-" + round, 3, 1);
            TripPlace place = c.places().get(0);
            List<HttpRequest> requests = new ArrayList<>();
            for (User editor : c.editors()) {
                requests.add(request(editor, "/api/trip-places/" + place.getId() + "/details")
                        .header("If-Match", "\"" + place.getVersion() + "\"")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"booked\":true}")).build());
            }
            List<Reply> replies = race(requests);
            histogram(replies, statuses);

            assertThat(replies.stream().filter(r -> r.status() == 200)).hasSize(1);
            assertThat(replies.stream().filter(r -> r.status() == 409)).hasSize(2)
                    .allMatch(r -> r.body().contains("\"code\":\"VERSION_CONFLICT\""));
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=? and type='PLACE_BOOKED'",
                    Integer.class, c.trip().getId())).isOne();
        }
        System.out.println("[T103-http] book x3 same If-Match " + statuses);
    }

    @Test
    void 주인이_여행을_지우는_동안_세_명이_편집하고_한_명이_참여해도_5xx가_없고_남는_행이_없다() throws Exception {
        Map<Integer, Integer> statuses = new TreeMap<>();
        for (int round = 0; round < ROUNDS; round++) {
            // 참여한 사람은 여행이 남으면 멤버라서 여행을 지운 뒤에 지워야 한다. 정리는 거꾸로 도므로 먼저 만든다.
            User joiner = user("hh3-" + round + "-joiner", "늦은 친구");
            Crew c = crew("hh3-" + round, 3, 3);
            String token = shareLinks.createOrGet(c.trip(), c.owner()).link().getToken();
            List<HttpRequest> requests = List.of(
                    request(c.owner(), "/api/trips/" + c.trip().getId()).DELETE().build(),
                    request(c.editors().get(0), "/api/trip-places/" + c.places().get(0).getId() + "/details")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"booked\":true}")).build(),
                    request(c.editors().get(1), "/api/trip-places/" + c.places().get(1).getId())
                            .DELETE().build(),
                    request(c.editors().get(2), "/api/trip-places/" + c.places().get(2).getId() + "/order")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"direction\":\"UP\"}")).build(),
                    request(joiner, "/api/public/trips/" + token + "/join")
                            .POST(HttpRequest.BodyPublishers.noBody()).build());
            List<Reply> replies = race(requests);
            histogram(replies, statuses);

            assertThat(replies).allMatch(r -> r.status() < 500);
            if (replies.get(0).status() == 204) {
                long id = c.trip().getId();
                for (String table : List.of("trips", "itineraries", "trip_members", "trip_activity", "trip_share_links")) {
                    String column = table.equals("trips") ? "id" : "trip_id";
                    assertThat(jdbc.queryForObject("select count(*) from " + table + " where " + column + "=?",
                            Integer.class, id)).as(table).isZero();
                }
                assertThat(jdbc.queryForObject("select count(*) from trip_places where itinerary_id=?",
                        Integer.class, c.day().getId())).isZero();
            }
        }
        System.out.println("[T103-http] deleteTrip + 3 edits + join " + statuses);
    }
}

package com.trova.backend.controller;

import com.jayway.jsonpath.JsonPath;
import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.events.TripChangedEvent;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.service.TripChanges;
import com.trova.backend.service.TripService;
import com.trova.backend.service.TripShareLinkService;
import com.trova.backend.support.Cleanups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 여러 사람이 같은 여행을 동시에 건드릴 때(T103). 요청은 테스트 트랜잭션 없이 운영처럼 각자 트랜잭션에서 돈다.
 * 스레드들은 출발 신호(CountDownLatch) 하나를 함께 기다렸다가 동시에 요청을 보낸다. 경합은 매번 같은 순서로 일어나지 않으므로
 * 시나리오마다 ROUNDS번 새 여행으로 되풀이하고, 어느 순서로 끝나도 지켜야 하는 것(500 없음, 순서 겹침 없음, 고아 없음)만 확인한다.
 */
@SpringBootTest(properties = "app.share-link.public-per-minute=100000")
@AutoConfigureMockMvc
class TripCollabConcurrencyTest {

    static final int ROUNDS = Integer.getInteger("trova.concurrency.rounds", 20);

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private TripRepository tripRepository;
    @Autowired private ItineraryRepository itineraryRepository;
    @Autowired private TripPlaceRepository tripPlaceRepository;
    @Autowired private PlaceRepository placeRepository;
    @Autowired private TripService tripService;
    @Autowired private TripShareLinkService shareLinks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EventLog eventLog;
    @Autowired private TripConflictHandler conflictHandler;

    // embedding 칸은 pgvector라 H2 스키마에 없다(TripControllerTest와 같은 이유).
    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;
    // 기본은 실제 메서드를 그대로 부른다. 순서를 고정하는 시험만 기록 직후에 멈추게 한다.
    @MockitoSpyBean private TripChanges tripChanges;

    private final Cleanups cleanups = new Cleanups();
    private final Map<String, Integer> outcome = new TreeMap<>();

    /** 커밋 뒤 나간 실시간 변경 이벤트를 모은다. 받는 스레드가 요청 스레드와 다를 수 있어 스레드 안전한 목록이다. */
    static class EventLog {
        final List<TripChangedEvent> events = new CopyOnWriteArrayList<>();

        @EventListener
        void on(TripChangedEvent event) {
            events.add(event);
        }

        List<TripChangedEvent> of(long tripId) {
            return events.stream().filter(e -> e.tripId() == tripId).toList();
        }
    }

    @TestConfiguration
    static class Events {
        @Bean
        EventLog eventLog() {
            return new EventLog();
        }
    }

    // 운영의 임베딩 확인은 저장소의 네이티브 조회라 실행 전에 바뀐 엔티티를 모두 DB로 내보낸다. 목으로 바꾸면 그 flush가
    // 사라져 장소 끼워 넣기의 잠금 순서 문제가 PostgreSQL 판에서도 드러나지 않으므로 저장소로 같은 flush를 하게 한다(T104).
    // 저장소를 거쳐야 운영처럼 JPA 예외가 스프링 예외로 바뀐다.
    @BeforeEach
    void flushLikeEmbeddingLookup() {
        doAnswer(invocation -> {
            tripPlaceRepository.flush();
            return null;
        }).when(placeEmbeddingService).ensureEmbeddings(anyList());
    }

    @AfterEach
    void cleanUp() {
        if (!outcome.isEmpty()) System.out.println("[T103] " + outcome);
        outcome.clear();
        cleanups.runAll();
    }

    private RequestPostProcessor loginAs(String sub) {
        ClientRegistration google = ClientRegistration.withRegistrationId("google")
                .clientId("test-client-id")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .tokenUri("https://oauth2.googleapis.com/token")
                .userInfoUri("https://openidconnect.googleapis.com/v1/userinfo")
                .userNameAttributeName("sub")
                .build();
        return oauth2Login().clientRegistration(google).attributes(attrs -> {
            attrs.put("sub", sub);
            attrs.put("name", sub);
        });
    }

    private record Setup(String prefix, User owner, User editor, User second, Trip trip, Itinerary day1,
                         List<TripPlace> places) {
        String sub(User user) {
            return user.getProviderUserId();
        }
    }

    /** 주인, 편집자 둘, 하루짜리 여행, 그날 장소 placeCount개(방문 순서 1..n). */
    private Setup setup(String prefix, int placeCount) {
        User owner = userRepository.save(new User("google", prefix + "-owner", "주인", null));
        User editor = userRepository.save(new User("google", prefix + "-editor", "민지", null));
        User second = userRepository.save(new User("google", prefix + "-second", "수아", null));
        LocalDate start = LocalDate.of(2027, 2, 1);
        Trip trip = tripRepository.save(new Trip(owner, "부산 여행", start, start));
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        trip.getMembers().add(new TripMember(second, TripMember.Role.EDITOR));
        trip = tripRepository.saveAndFlush(trip);
        Itinerary day1 = itineraryRepository.save(new Itinerary(trip, 1, start));
        List<TripPlace> places = new ArrayList<>();
        for (int i = 1; i <= placeCount; i++) {
            places.add(tripPlaceRepository.saveAndFlush(new TripPlace(day1, "장소" + i, "부산", "cafe",
                    35.10 + i * 0.01, 129.00 + i * 0.01, null, "부산", i, PlaceSource.NORMAL, null)));
        }
        Setup s = new Setup(prefix, owner, editor, second, trip, day1, places);
        Long tripId = trip.getId();
        cleanups.add(() -> {
            if (tripRepository.existsById(tripId)) tripService.deleteTrip(owner, tripId);
            jdbc.update("delete from user_preference_signals where user_id in (?,?,?)",
                    owner.getId(), editor.getId(), second.getId());
            userRepository.deleteAll(List.of(owner, editor, second));
        });
        return s;
    }

    private Place catalogPlace(String googlePlaceId, double lat, double lng) {
        Place place = placeRepository.save(new Place(googlePlaceId, "카탈로그 " + googlePlaceId, "cafe", 4.5, 10, null,
                lat, lng, "부산"));
        cleanups.add(() -> {
            jdbc.update("delete from user_preference_signals where place_id=?", place.getId());
            placeRepository.deleteById(place.getId());
        });
        return place;
    }

    /** 요청들을 출발 신호에 맞춰 동시에 보내고 상태 코드를 요청 순서대로 돌려준다. */
    private List<Integer> race(List<RequestBuilder> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            for (RequestBuilder request : requests) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    // 출발 신호를 못 받고 시간이 다 돼 혼자 출발하면 경합이 아니므로 그 판은 실패로 본다.
                    if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("출발 신호를 받지 못했다");
                    MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
                    return response.getStatus();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) statuses.add(future.get(30, TimeUnit.SECONDS));
            return statuses;
        }
    }

    private void count(String label, List<Integer> statuses) {
        outcome.merge(label + "=" + statuses, 1, Integer::sum);
    }

    private List<Integer> visitOrders(Itinerary day) {
        return jdbc.queryForList("select visit_order from trip_places where itinerary_id=? order by visit_order",
                Integer.class, day.getId());
    }

    private int activities(Trip trip) {
        return jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class, trip.getId());
    }

    private long tripVersion(Trip trip) {
        return jdbc.queryForObject("select version from trips where id=?", Long.class, trip.getId());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, String body) {
        return builder.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** 순서 값이 겹치지 않고 1부터 빈틈없이 이어진다. */
    private static void assertContiguous(List<Integer> orders) {
        List<Integer> expected = new ArrayList<>();
        for (int i = 1; i <= orders.size(); i++) expected.add(i);
        assertThat(orders).as("방문 순서").isEqualTo(expected);
    }

    // ---- 1. 같은 날 장소를 동시에 추가·삭제·순서 변경 ----

    @Test
    void 두_편집자가_같은_날_다른_장소를_동시에_추가해도_순서가_겹치지_않고_성공한_만큼만_남는다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc1-" + round, 2);
            catalogPlace("cc1-a-" + round, 35.2, 129.2);
            catalogPlace("cc1-b-" + round, 35.3, 129.3);
            String url = "/api/trips/" + s.trip().getId() + "/days/1/places";
            List<Integer> statuses = race(List.of(
                    json(post(url).with(loginAs(s.sub(s.editor()))), "{\"googlePlaceId\":\"cc1-a-" + round + "\"}"),
                    json(post(url).with(loginAs(s.sub(s.second()))), "{\"googlePlaceId\":\"cc1-b-" + round + "\"}")));
            count("add,add", statuses);

            assertThat(statuses).allMatch(code -> code == 200 || code == 409).contains(200);
            long added = statuses.stream().filter(code -> code == 200).count();
            List<Integer> orders = visitOrders(s.day1());
            assertThat(orders).hasSize(2 + (int) added);
            assertContiguous(orders);
            assertThat(activities(s.trip())).isEqualTo(added);
        }
    }

    @Test
    void 두_편집자가_같은_날_다른_장소를_동시에_지우고_옮겨도_순서가_겹치지_않는다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc2-" + round, 4);
            List<Integer> statuses = race(List.of(
                    delete("/api/trip-places/" + s.places().get(1).getId()).with(loginAs(s.sub(s.editor()))),
                    json(patch("/api/trip-places/" + s.places().get(3).getId() + "/order")
                            .with(loginAs(s.sub(s.second()))), "{\"direction\":\"UP\"}")));
            count("remove,reorder", statuses);

            assertThat(statuses.get(0)).isIn(204, 409);
            assertThat(statuses.get(1)).isIn(200, 409);
            assertThat(statuses).anyMatch(code -> code == 200 || code == 204);
            List<Integer> orders = visitOrders(s.day1());
            assertThat(orders).doesNotHaveDuplicates();
        }
    }

    @Test
    void 지운_뒤_장소를_추가하고_옮겨도_방문_순서가_겹치지_않는다() throws Exception {
        // 동시성이 아니라 차례대로 해도 생기는지 먼저 본다. 지운 자리를 메우지 않으면 다음 추가가 같은 순서 값을 받는다.
        Setup s = setup("cc3", 3);
        catalogPlace("cc3-new", 35.4, 129.4);
        mockMvc.perform(delete("/api/trip-places/" + s.places().get(1).getId()).with(loginAs(s.sub(s.editor()))))
                .andReturn();
        int added = mockMvc.perform(json(post("/api/trips/" + s.trip().getId() + "/days/1/places")
                        .with(loginAs(s.sub(s.editor()))), "{\"googlePlaceId\":\"cc3-new\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(added).isEqualTo(200);

        List<Integer> orders = visitOrders(s.day1());
        assertThat(orders).hasSize(3).doesNotHaveDuplicates();

        // 새로 넣은 장소를 한 칸 올리면 실제로 세 번째 장소 앞에 와야 한다(같은 순서 값끼리 바꾸면 아무것도 안 바뀐다).
        Long newId = jdbc.queryForObject("select id from trip_places where itinerary_id=? and google_place_id='cc3-new'",
                Long.class, s.day1().getId());
        int moved = mockMvc.perform(json(patch("/api/trip-places/" + newId + "/order")
                        .with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(moved).isEqualTo(200);
        assertThat(jdbc.queryForList("select id from trip_places where itinerary_id=? order by visit_order, id",
                Long.class, s.day1().getId()))
                .containsExactly(s.places().get(0).getId(), newId, s.places().get(2).getId());
    }

    @Test
    void 예전에_순서_값이_겹친_날에서도_한_칸_올리기가_실제로_순서를_바꾼다() throws Exception {
        // 이미 운영 DB에 생겼을 수 있는 겹친 값(1, 3, 3)에서 시작한다. 화면은 같은 값이면 id 순서로 보여 준다.
        Setup s = setup("cc3b", 3);
        jdbc.update("update trip_places set visit_order=3 where id=?", s.places().get(1).getId());
        Long last = s.places().get(2).getId();

        int moved = mockMvc.perform(json(patch("/api/trip-places/" + last + "/order")
                        .with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(moved).isEqualTo(200);
        assertThat(jdbc.queryForList("select id from trip_places where itinerary_id=? order by visit_order, id",
                Long.class, s.day1().getId()))
                .containsExactly(s.places().get(0).getId(), last, s.places().get(1).getId());
        assertThat(visitOrders(s.day1())).doesNotHaveDuplicates();
    }

    /** 앱이 받는 상세(GET)와 상세를 돌려주는 제목 바꾸기(PATCH) 응답의 첫날 장소 id 순서. 둘이 같아야 한다. */
    private List<Long> dayOrderFromApi(Setup s) throws Exception {
        String detail = mockMvc.perform(get("/api/trips/" + s.trip().getId()).with(loginAs(s.sub(s.editor()))))
                .andReturn().getResponse().getContentAsString();
        String renamed = mockMvc.perform(json(patch("/api/trips/" + s.trip().getId() + "/title")
                        .with(loginAs(s.sub(s.owner()))), "{\"title\":\"부산 여행\"}"))
                .andReturn().getResponse().getContentAsString();
        List<Number> fromDetail = JsonPath.read(detail, "$.days[0].places[*].id");
        List<Number> fromRename = JsonPath.read(renamed, "$.days[0].places[*].id");
        List<Long> ids = fromDetail.stream().map(Number::longValue).toList();
        assertThat(fromRename.stream().map(Number::longValue).toList()).as("제목 바꾸기 응답").isEqualTo(ids);
        return ids;
    }

    @Test
    void 순서_값이_겹친_날에서_상세_API_순서가_한_칸_옮기기의_기준과_같다() throws Exception {
        Setup s = setup("cc3c", 3);
        Long first = s.places().get(0).getId();
        Long middle = s.places().get(1).getId();
        Long last = s.places().get(2).getId();
        jdbc.update("update trip_places set visit_order=3 where id=?", middle);

        // 겹친 값(1, 3, 3)은 id 순서로 보인다. 화면에서 맨 아래인 장소를 올리면 화면에서 바로 위였던 장소와 자리를 바꾼다.
        assertThat(dayOrderFromApi(s)).containsExactly(first, middle, last);
        int moved = mockMvc.perform(json(patch("/api/trip-places/" + last + "/order")
                        .with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(moved).isEqualTo(200);
        assertThat(dayOrderFromApi(s)).containsExactly(first, last, middle);
    }

    private Map<Long, Long> placeVersions(Itinerary day) {
        Map<Long, Long> versions = new TreeMap<>();
        jdbc.queryForList("select id, version from trip_places where itinerary_id=?", day.getId())
                .forEach(row -> versions.put(((Number) row.get("id")).longValue(), ((Number) row.get("version")).longValue()));
        return versions;
    }

    @Test
    void 다시_매기기는_순서_값이_실제로_바뀐_장소의_버전만_올린다() throws Exception {
        Setup s = setup("cc3d", 3);
        catalogPlace("cc3d-a", 35.4, 129.4);
        catalogPlace("cc3d-b", 35.5, 129.5);
        String url = "/api/trips/" + s.trip().getId() + "/days/1/places";

        // 빈틈없는 날(1, 2, 3)에 맨 끝으로 담으면 다시 매겨도 값이 그대로라 기존 장소의 버전은 그대로다.
        Map<Long, Long> before = placeVersions(s.day1());
        assertThat(mockMvc.perform(json(post(url).with(loginAs(s.sub(s.editor()))), "{\"googlePlaceId\":\"cc3d-a\"}"))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        Map<Long, Long> afterAdd = placeVersions(s.day1());
        before.forEach((id, version) -> assertThat(afterAdd.get(id)).as("장소 " + id).isEqualTo(version));

        // 가운데를 지운 뒤(1, 3, 4) 담으면 3과 4만 2와 3으로 당겨지고 첫 장소는 그대로다.
        mockMvc.perform(delete("/api/trip-places/" + s.places().get(1).getId()).with(loginAs(s.sub(s.editor()))))
                .andReturn();
        Map<Long, Long> beforeRenumber = placeVersions(s.day1());
        assertThat(mockMvc.perform(json(post(url).with(loginAs(s.sub(s.editor()))), "{\"googlePlaceId\":\"cc3d-b\"}"))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        Map<Long, Long> afterRenumber = placeVersions(s.day1());
        Long first = s.places().get(0).getId();
        assertThat(afterRenumber.get(first)).as("그대로인 첫 장소").isEqualTo(beforeRenumber.get(first));
        beforeRenumber.keySet().stream().filter(id -> !id.equals(first)).forEach(id ->
                assertThat(afterRenumber.get(id)).as("당겨진 장소 " + id).isEqualTo(beforeRenumber.get(id) + 1));
        assertContiguous(visitOrders(s.day1()));
    }

    // ---- 2. 지우는 순간 다른 사람이 같은 장소를 예약·수정·교체 ----

    @Test
    void 한_사람이_장소를_지우는_순간_다른_사람이_예약해도_500이_없고_지워졌으면_예약도_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc4-" + round, 2);
            TripPlace target = s.places().get(0);
            List<Integer> statuses = race(List.of(
                    delete("/api/trip-places/" + target.getId()).with(loginAs(s.sub(s.editor()))),
                    json(patch("/api/trip-places/" + target.getId() + "/details").with(loginAs(s.sub(s.second()))),
                            "{\"booked\":true}")));
            count("remove,book", statuses);

            assertThat(statuses.get(0)).isIn(204, 409);
            assertThat(statuses.get(1)).isIn(200, 404, 409);
            boolean exists = tripPlaceRepository.existsById(target.getId());
            assertThat(exists).isEqualTo(statuses.get(0) != 204);
            if (exists) {
                assertThat(jdbc.queryForObject("select count(*) from trip_places where id=? and booked_by_user_id is not null",
                        Integer.class, target.getId())).isEqualTo(statuses.get(1) == 200 ? 1 : 0);
            }
        }
    }

    @Test
    void 한_사람이_장소를_지우는_순간_다른_사람이_메모를_쓰거나_교체해도_500이_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc5-" + round, 2);
            catalogPlace("cc5-alt-" + round, 35.5, 129.5);
            TripPlace target = s.places().get(0);
            boolean replace = round % 2 == 1;
            RequestBuilder other = replace
                    ? json(post("/api/trip-places/" + target.getId() + "/replace").with(loginAs(s.sub(s.second()))),
                            "{\"googlePlaceId\":\"cc5-alt-" + round + "\"}")
                    : json(patch("/api/trip-places/" + target.getId() + "/details").with(loginAs(s.sub(s.second()))),
                            "{\"memo\":\"늦게 쓴 메모\",\"visitStartTime\":\"10:00\"}");
            List<Integer> statuses = race(List.of(
                    delete("/api/trip-places/" + target.getId()).with(loginAs(s.sub(s.editor()))), other));
            count(replace ? "remove,replace" : "remove,details", statuses);

            assertThat(statuses.get(0)).isIn(204, 409);
            assertThat(statuses.get(1)).isIn(200, 404, 409);
            assertThat(statuses).anyMatch(code -> code == 200 || code == 204);
        }
    }

    // ---- 3. 같은 장소의 예약 표시 ----

    @Test
    void 두_사람이_같은_장소를_동시에_예약하면_체크한_사람은_한_명이고_기록도_하나다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc6-" + round, 1);
            String url = "/api/trip-places/" + s.places().get(0).getId() + "/details";
            List<Integer> statuses = race(List.of(
                    json(patch(url).with(loginAs(s.sub(s.editor()))), "{\"booked\":true}"),
                    json(patch(url).with(loginAs(s.sub(s.second()))), "{\"booked\":true}")));
            count("book,book", statuses);

            assertThat(statuses).allMatch(code -> code == 200 || code == 409).contains(200);
            Long bookedBy = jdbc.queryForObject("select booked_by_user_id from trip_places where id=?", Long.class,
                    s.places().get(0).getId());
            assertThat(bookedBy).isIn(s.editor().getId(), s.second().getId());
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=? and type='PLACE_BOOKED'",
                    Integer.class, s.trip().getId())).isOne();
        }
    }

    @Test
    void 한_사람은_예약하고_주인은_동시에_풀면_최종_상태와_기록이_맞는다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc7-" + round, 1);
            TripPlace place = s.places().get(0);
            // 편집자가 먼저 체크해 둔 장소를 두 번째 편집자가 다시 체크하는 동안 주인이 푼다.
            place.markBooked(s.editor().getId(), LocalDateTime.of(2026, 12, 23, 9, 0));
            tripPlaceRepository.saveAndFlush(place);
            String url = "/api/trip-places/" + place.getId() + "/details";
            List<Integer> statuses = race(List.of(
                    json(patch(url).with(loginAs(s.sub(s.owner()))), "{\"booked\":false}"),
                    json(patch(url).with(loginAs(s.sub(s.second()))), "{\"booked\":true}")));
            count("unbook,book", statuses);

            assertThat(statuses).allMatch(code -> code == 200 || code == 409);
            Map<String, Object> row = jdbc.queryForMap("select booked_at, booked_by_user_id from trip_places where id=?",
                    place.getId());
            // 표시가 있으면 시각과 사람이 함께 있고, 없으면 둘 다 없다.
            assertThat(row.get("BOOKED_AT") == null).isEqualTo(row.get("BOOKED_BY_USER_ID") == null);
            int unbooked = jdbc.queryForObject(
                    "select count(*) from trip_activity where trip_id=? and type='PLACE_UNBOOKED'", Integer.class,
                    s.trip().getId());
            int booked = jdbc.queryForObject(
                    "select count(*) from trip_activity where trip_id=? and type='PLACE_BOOKED'", Integer.class,
                    s.trip().getId());
            // 기록을 차례로 다시 놓으면 최종 상태가 나와야 한다(처음은 체크된 상태).
            boolean finalBooked = row.get("BOOKED_AT") != null;
            assertThat(finalBooked).isEqualTo(unbooked == booked);
        }
    }

    // ---- 4. 초대 링크 동시 수락 ----

    @Test
    void 같은_사람이_같은_링크를_동시에_두_번_수락해도_멤버는_한_줄이다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc8-" + round, 0);
            User joiner = userRepository.save(new User("google", "cc8-joiner-" + round, "친구", null));
            cleanups.add(() -> userRepository.delete(joiner));
            String token = shareLinks.createOrGet(s.trip(), s.owner()).link().getToken();
            String url = "/api/public/trips/" + token + "/join";
            List<Integer> statuses = race(List.of(
                    post(url).with(loginAs("cc8-joiner-" + round)),
                    post(url).with(loginAs("cc8-joiner-" + round))));
            count("join,join", statuses);

            assertThat(statuses).containsOnly(200);
            assertThat(jdbc.queryForObject("select count(*) from trip_members where trip_id=? and user_id=?",
                    Integer.class, s.trip().getId(), joiner.getId())).isOne();
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=? and type='MEMBER_JOINED'",
                    Integer.class, s.trip().getId())).isOne();
        }
    }

    @Test
    void 여러_사람이_동시에_수락해도_10명을_넘지_않는다() throws Exception {
        int joiners = 9;
        for (int round = 0; round < ROUNDS; round++) {
            // 주인과 편집자 둘로 3명이 있으니 남은 자리는 7개다.
            Setup s = setup("cc9-" + round, 0);
            String token = shareLinks.createOrGet(s.trip(), s.owner()).link().getToken();
            List<RequestBuilder> requests = new ArrayList<>();
            for (int i = 0; i < joiners; i++) {
                User joiner = userRepository.save(new User("google", "cc9-" + round + "-j" + i, "친구" + i, null));
                cleanups.add(() -> userRepository.delete(joiner));
                requests.add(post("/api/public/trips/" + token + "/join").with(loginAs(joiner.getProviderUserId())));
            }
            List<Integer> statuses = race(requests);
            count("join x9", List.of((int) statuses.stream().filter(c -> c == 200).count(),
                    (int) statuses.stream().filter(c -> c == 409).count()));

            assertThat(statuses).allMatch(code -> code == 200 || code == 409);
            assertThat(statuses.stream().filter(code -> code == 200).count()).isEqualTo(7);
            assertThat(jdbc.queryForObject("select count(*) from trip_members where trip_id=?",
                    Integer.class, s.trip().getId())).isEqualTo(10);
        }
    }

    // ---- 5. 여행 삭제·내보내기·나가기와 편집이 겹칠 때 ----

    private void assertNoOrphans(long tripId) {
        for (String table : List.of("itineraries", "trip_members", "trip_activity", "trip_share_links")) {
            assertThat(jdbc.queryForObject("select count(*) from " + table + " where trip_id=?", Integer.class, tripId))
                    .as(table).isZero();
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from trip_places where itinerary_id not in (select id from itineraries)",
                Integer.class)).as("trip_places").isZero();
    }

    @Test
    void 주인이_여행을_지우는_동안_멤버가_편집해도_500과_고아_데이터가_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc10-" + round, 2);
            catalogPlace("cc10-a-" + round, 35.6, 129.6);
            RequestBuilder edit = switch (round % 4) {
                case 0 -> json(post("/api/trips/" + s.trip().getId() + "/days/1/places").with(loginAs(s.sub(s.editor()))),
                        "{\"googlePlaceId\":\"cc10-a-" + round + "\"}");
                case 1 -> json(patch("/api/trip-places/" + s.places().get(0).getId() + "/details")
                        .with(loginAs(s.sub(s.editor()))), "{\"booked\":true,\"memo\":\"m\"}");
                // 첫 장소 뒤에 끼워 넣어 뒤 장소의 순서 값을 다시 매기게 한다(T104).
                case 3 -> json(post("/api/trip-places/insert").with(loginAs(s.sub(s.editor()))),
                        "{\"afterTripPlaceId\":" + s.places().get(0).getId() + ",\"googlePlaceId\":\"cc10-a-" + round + "\"}");
                default -> json(patch("/api/trip-places/" + s.places().get(1).getId() + "/order")
                        .with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}");
            };
            long deadlocksBefore = conflictHandler.deadlocksCaught();
            List<Integer> statuses = race(List.of(
                    delete("/api/trips/" + s.trip().getId()).with(loginAs(s.sub(s.owner()))), edit));
            count("deleteTrip,edit" + round % 4, statuses);

            // 잠금 순서가 맞으면 교착이 없다. 409를 허용하면 교착을 409로 바꾸는 안전장치가 순서 문제를 가려서
            // lockForDelete를 되돌려도 통과했다(T104). 그래서 안전장치가 잡은 횟수와 409를 함께 막는다.
            assertThat(conflictHandler.deadlocksCaught()).as("안전장치가 잡은 교착").isEqualTo(deadlocksBefore);
            assertThat(statuses.get(0)).isEqualTo(204);
            assertThat(statuses.get(1)).isIn(200, 404);
            assertNoOrphans(s.trip().getId());
        }
    }

    @Test
    void 주인이_여행을_지우는_동안_멤버가_순서_값에_빈자리가_있는_날에_장소를_담아도_교착이_없다() throws Exception {
        // 동시에 출발시키면 삭제가 거의 늘 먼저 끝나 고치기 전 코드도 PostgreSQL에서 4번 중 1번만 교착이 났다(T105).
        // 그래서 담기가 임베딩 확인에 들어간 순간 삭제를 보내고, 삭제가 끝났거나 잠금을 기다리는 것을 DB에서 본 뒤 담기를 이어 간다.
        // 고친 코드에서는 담기가 아직 아무 행도 잡지 않아 삭제가 끝까지 가고, 담기는 지워진 여행에 기록하려다 404다.
        // 고치기 전에는 다시 매긴 장소 행이 이미 DB로 나가 있어 삭제는 그 행을, 담기는 여행 행을 기다리며 교착했다.
        // 이 시험이 지키는 것은 담기 쪽 순서뿐이다. 임베딩 확인을 기록보다 먼저, 기록을 형제 장소를 다시 매기기보다 먼저 한다.
        // 삭제 쪽 lockForDelete를 빼도 통과한다. 담기가 멈춘 동안 아무 행도 쥐지 않아 삭제가 어느 잠금으로 시작하든 끝까지 가기
        // 때문이다(T106에서 PostgreSQL 판으로 확인). lockForDelete는 바로 아래 시험이 지킨다.
        int rounds = Math.min(ROUNDS, 5);
        for (int round = 0; round < rounds; round++) {
            Setup s = setup("cc13-" + round, 2);
            catalogPlace("cc13-a-" + round, 35.6, 129.6);
            // 장소를 지운 뒤처럼 순서 값에 빈자리를 둔다. 담기가 뒤 장소의 순서 값을 다시 매겨 그 장소 행을 쓰게 된다.
            jdbc.update("update trip_places set visit_order=3 where id=?", s.places().get(1).getId());
            CountDownLatch inEmbedding = new CountDownLatch(1);
            CountDownLatch deleteHoldsTrip = new CountDownLatch(1);
            doAnswer(invocation -> {
                tripPlaceRepository.flush();
                inEmbedding.countDown();
                if (!deleteHoldsTrip.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("삭제가 여행 행을 잡았다는 신호가 오지 않음");
                }
                return null;
            }).when(placeEmbeddingService).ensureEmbeddings(anyList());
            long deadlocksBefore = conflictHandler.deadlocksCaught();
            List<Integer> statuses = new ArrayList<>();
            RequestBuilder addRequest = json(post("/api/trips/" + s.trip().getId() + "/days/1/places")
                    .with(loginAs(s.sub(s.editor()))), "{\"googlePlaceId\":\"cc13-a-" + round + "\"}");
            RequestBuilder deleteRequest = delete("/api/trips/" + s.trip().getId()).with(loginAs(s.sub(s.owner())));
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Integer> add = pool.submit(() -> mockMvc.perform(addRequest).andReturn().getResponse().getStatus());
                assertThat(inEmbedding.await(10, TimeUnit.SECONDS)).as("담기가 임베딩 확인에 들어감").isTrue();
                Future<Integer> remove = pool.submit(() ->
                        mockMvc.perform(deleteRequest).andReturn().getResponse().getStatus());
                awaitDeleteDoneOrWaiting(remove);
                deleteHoldsTrip.countDown();
                statuses.add(remove.get(30, TimeUnit.SECONDS));
                statuses.add(add.get(30, TimeUnit.SECONDS));
            }
            count("deleteTrip,addWithGap", statuses);

            // 안전장치가 교착을 409로 바꾸므로 409를 허용하면 잠금 순서 문제가 가려진다(6.2와 같은 이유).
            assertThat(conflictHandler.deadlocksCaught()).as("안전장치가 잡은 교착").isEqualTo(deadlocksBefore);
            assertThat(statuses.get(0)).isEqualTo(204);
            // 삭제가 끝났거나 잠금을 기다리는 것을 본 뒤 담기를 이어 가므로 담기는 늘 진다.
            assertThat(statuses.get(1)).isEqualTo(404);
            assertNoOrphans(s.trip().getId());
        }
    }

    @Test
    void 멤버가_변경을_기록한_뒤_주인이_여행을_지우면_삭제가_처음부터_기다려_교착이_없다() throws Exception {
        // lockForDelete를 지키는 순서 고정 시험(T106). 편집이 변경 기록을 넣어 여행 행에 FOR KEY SHARE를 쥔 순간 멈추고
        // 삭제를 보낸다. lockForDelete의 for update는 그 공유 잠금과 부딪혀 삭제가 첫 문장에서 기다리고, 편집이 커밋된 뒤
        // 지운다(편집 200, 삭제 204). lockForDelete를 빼면 삭제의 lockById(for no key update)는 공유 잠금과 부딪히지 않아
        // 장소를 지우다 여행 행 삭제에서 편집을 기다리고, 이어 간 편집은 여행 버전을 올리려고 삭제를 기다려 교착한다.
        // H2는 외래 키 검사로 부모 행을 잠그지 않아 이 차이가 없으므로 PostgreSQL 판에서만 돈다.
        assumeTrue(isPostgres(), "외래 키 공유 잠금은 PostgreSQL에서만 재현된다");
        int rounds = Math.min(ROUNDS, 3);
        for (int round = 0; round < rounds; round++) {
            Setup s = setup("cc14-" + round, 2);
            CountDownLatch recorded = new CountDownLatch(1);
            CountDownLatch deleteWaiting = new CountDownLatch(1);
            doAnswer(invocation -> {
                invocation.callRealMethod();
                recorded.countDown();
                if (!deleteWaiting.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("삭제가 끝났거나 기다린다는 신호가 오지 않음");
                }
                return null;
            }).when(tripChanges).record(any(Trip.class), any(User.class), eq("PLACE_DETAILS"), anyString());
            long deadlocksBefore = conflictHandler.deadlocksCaught();
            List<Integer> statuses = new ArrayList<>();
            RequestBuilder editRequest = json(patch("/api/trip-places/" + s.places().get(0).getId() + "/details")
                    .with(loginAs(s.sub(s.editor()))), "{\"memo\":\"m\"}");
            RequestBuilder deleteRequest = delete("/api/trips/" + s.trip().getId()).with(loginAs(s.sub(s.owner())));
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Integer> edit = pool.submit(() -> mockMvc.perform(editRequest).andReturn().getResponse().getStatus());
                assertThat(recorded.await(10, TimeUnit.SECONDS)).as("편집이 변경 기록을 넣음").isTrue();
                Future<Integer> remove = pool.submit(() ->
                        mockMvc.perform(deleteRequest).andReturn().getResponse().getStatus());
                awaitDeleteDoneOrWaiting(remove);
                assertThat(remove.isDone()).as("삭제는 편집의 공유 잠금을 기다려야 한다").isFalse();
                deleteWaiting.countDown();
                statuses.add(remove.get(30, TimeUnit.SECONDS));
                statuses.add(edit.get(30, TimeUnit.SECONDS));
            }
            count("recordedEdit,deleteTrip", statuses);

            assertThat(conflictHandler.deadlocksCaught()).as("안전장치가 잡은 교착").isEqualTo(deadlocksBefore);
            assertThat(statuses).containsExactly(204, 200);
            assertNoOrphans(s.trip().getId());
        }
    }

    private boolean isPostgres() {
        return "PostgreSQL".equals(jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getDatabaseProductName()));
    }

    /**
     * 삭제가 끝났거나 삭제 세션이 DB 잠금을 기다리는 것을 볼 때까지 기다린다. 다른 요청은 시험이 멈춰 둔 상태라 잠금을
     * 기다릴 수 있는 세션은 삭제뿐이다. 행 잠금은 잡은 쪽에서는 DB 목록에 보이지 않으므로, 이것만으로 삭제가 어느 문장에서
     * 기다리는지(lockForDelete인지 그 뒤인지)는 알 수 없다.
     */
    private void awaitDeleteDoneOrWaiting(Future<Integer> remove) throws Exception {
        String waitingSql = isPostgres()
                ? "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'"
                : "select count(*) from information_schema.sessions where blocker_id is not null";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (remove.isDone()) return;
            Integer waiting = jdbc.queryForObject(waitingSql, Integer.class);
            if (waiting != null && waiting > 0) return;
            Thread.sleep(10);
        }
        throw new AssertionError("삭제가 10초 안에 끝나지도 잠금을 기다리지도 않았다");
    }

    @Test
    void 주인이_멤버를_내보내는_동안_그_멤버가_편집하면_둘_중_하나만_먼저_끝나고_500이_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc11-" + round, 2);
            boolean leave = round % 2 == 1;
            String actor = leave ? s.sub(s.editor()) : s.sub(s.owner());
            List<Integer> statuses = race(List.of(
                    delete("/api/trips/" + s.trip().getId() + "/members/" + s.editor().getId()).with(loginAs(actor)),
                    json(patch("/api/trip-places/" + s.places().get(0).getId() + "/details")
                            .with(loginAs(s.sub(s.editor()))), "{\"memo\":\"나가기 직전 메모\"}")));
            count(leave ? "leave,edit" : "kick,edit", statuses);

            assertThat(statuses.get(0)).isIn(204, 409);
            assertThat(statuses.get(1)).isIn(200, 403, 409);
            boolean removed = jdbc.queryForObject("select count(*) from trip_members where trip_id=? and user_id=?",
                    Integer.class, s.trip().getId(), s.editor().getId()) == 0;
            assertThat(removed).isEqualTo(statuses.get(0) == 204);
            // 내보내진 뒤에 커밋된 편집은 없어야 한다: 편집이 200이면 그 기록은 내보내기 기록보다 앞선다.
            if (removed && statuses.get(1) == 200) {
                List<String> types = jdbc.queryForList(
                        "select type from trip_activity where trip_id=? order by id", String.class, s.trip().getId());
                assertThat(types).containsExactly("PLACE_DETAILS", "MEMBER_REMOVED");
            }
        }
    }

    // ---- 6. 같은 요청을 빠르게 두 번 ----

    @Test
    void 같은_사람이_같은_장소_추가를_두_번_눌러도_한_개만_생긴다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc12-" + round, 1);
            catalogPlace("cc12-a-" + round, 35.7, 129.7);
            String url = "/api/trips/" + s.trip().getId() + "/days/1/places";
            String body = "{\"googlePlaceId\":\"cc12-a-" + round + "\"}";
            List<Integer> statuses = race(List.of(
                    json(post(url).with(loginAs(s.sub(s.editor()))), body),
                    json(post(url).with(loginAs(s.sub(s.editor()))), body)));
            count("add,add(same)", statuses);

            assertThat(statuses).containsOnlyOnce(200).allMatch(code -> code == 200 || code == 409);
            assertThat(jdbc.queryForObject("select count(*) from trip_places where itinerary_id=? and google_place_id=?",
                    Integer.class, s.day1().getId(), "cc12-a-" + round)).isOne();
        }
    }

    @Test
    void 두_사람이_같은_If_Match로_같은_장소를_동시에_담으면_진_쪽이_최신_버전으로_다시_보낼_때_DUPLICATE_SAME_DAY다() throws Exception {
        // 앱 T87 질문. 중복 확인은 If-Match 확인 뒤에 요청마다 DB를 다시 읽으므로, 버전 충돌로 진 쪽이 최신 버전으로
        // 다시 보내면 이미 담긴 장소를 보고 같은 날 중복으로 거절해야 한다.
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc15-" + round, 1);
            catalogPlace("cc15-a-" + round, 35.8, 129.8);
            String url = "/api/trips/" + s.trip().getId() + "/days/1/places";
            String body = "{\"googlePlaceId\":\"cc15-a-" + round + "\"}";
            String ifMatch = "\"" + tripVersion(s.trip()) + "\"";
            List<User> actors = List.of(s.editor(), s.second());
            List<Integer> statuses = race(List.of(
                    json(post(url).with(loginAs(s.sub(actors.get(0)))).header("If-Match", ifMatch), body),
                    json(post(url).with(loginAs(s.sub(actors.get(1)))).header("If-Match", ifMatch), body)));
            count("add,add(same place, same If-Match)", statuses);

            assertThat(statuses).containsOnlyOnce(200).allMatch(code -> code == 200 || code == 409);
            User loser = actors.get(statuses.indexOf(409));
            MockHttpServletResponse retry = mockMvc.perform(json(post(url).with(loginAs(s.sub(loser)))
                    .header("If-Match", "\"" + tripVersion(s.trip()) + "\""), body)).andReturn().getResponse();
            assertThat(retry.getStatus()).isEqualTo(409);
            assertThat((String) JsonPath.read(retry.getContentAsString(), "$.code")).isEqualTo("DUPLICATE_SAME_DAY");
            assertThat(jdbc.queryForObject("select count(*) from trip_places where itinerary_id=? and google_place_id=?",
                    Integer.class, s.day1().getId(), "cc15-a-" + round)).isOne();
        }
    }

    @Test
    void 같은_장소_삭제와_순서_변경을_두_번_눌러도_500이_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc13-" + round, 3);
            String removeUrl = "/api/trip-places/" + s.places().get(0).getId();
            String orderUrl = "/api/trip-places/" + s.places().get(2).getId() + "/order";
            List<Integer> removes = race(List.of(
                    delete(removeUrl).with(loginAs(s.sub(s.editor()))),
                    delete(removeUrl).with(loginAs(s.sub(s.editor())))));
            List<Integer> moves = race(List.of(
                    json(patch(orderUrl).with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}"),
                    json(patch(orderUrl).with(loginAs(s.sub(s.editor()))), "{\"direction\":\"UP\"}")));
            count("remove x2", removes);
            count("up x2", moves);

            assertThat(removes).containsOnlyOnce(204).allMatch(code -> code == 204 || code == 404 || code == 409);
            assertThat(moves).contains(200).allMatch(code -> code == 200 || code == 409);
            assertThat(visitOrders(s.day1())).doesNotHaveDuplicates();
        }
    }

    // ---- 7. 실시간 이벤트 ----

    @Test
    void 동시에_성공한_편집마다_서로_다른_버전의_이벤트가_하나씩_나가고_마지막은_지금_버전이다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Setup s = setup("cc14-" + round, 3);
            long before = tripVersion(s.trip());
            List<Integer> statuses = race(List.of(
                    json(patch("/api/trip-places/" + s.places().get(0).getId() + "/details")
                            .with(loginAs(s.sub(s.editor()))), "{\"memo\":\"a\"}"),
                    json(patch("/api/trip-places/" + s.places().get(1).getId() + "/details")
                            .with(loginAs(s.sub(s.second()))), "{\"booked\":true}"),
                    json(patch("/api/trip-places/" + s.places().get(2).getId() + "/details")
                            .with(loginAs(s.sub(s.owner()))), "{\"visitStartTime\":\"09:00\"}")));
            count("details x3", statuses);
            long successes = statuses.stream().filter(code -> code == 200).count();
            long after = tripVersion(s.trip());

            // 이벤트는 커밋 뒤 다른 스레드에서 나가므로 잠깐 기다린다.
            long deadline = System.currentTimeMillis() + 3000;
            while (eventLog.of(s.trip().getId()).size() < successes && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            List<Long> versions = eventLog.of(s.trip().getId()).stream().map(TripChangedEvent::version).toList();
            assertThat(statuses).allMatch(code -> code == 200 || code == 409).contains(200);
            assertThat(versions).hasSize((int) successes).doesNotHaveDuplicates();
            assertThat(after - before).isEqualTo(successes);
            assertThat(versions.stream().mapToLong(Long::longValue).max().orElseThrow()).isEqualTo(after);
        }
    }
}

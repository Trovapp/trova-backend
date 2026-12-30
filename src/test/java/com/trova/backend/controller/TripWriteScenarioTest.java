package com.trova.backend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import com.trova.backend.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 여행 쓰기 왕복을 줄인 뒤에도 겉으로 보이는 것이 같은지 본다(#714).
 * S1 정상 흐름은 응답 본문·여행 버전 헤더·변경 기록·실시간 알림을 id를 이름으로 바꾼 기록으로 남기고(build/reports),
 * 고치기 전 코드에서 같은 시험을 돌린 기록과 비교했다. 기록의 내용은 아래 단정으로도 고정한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TripWriteScenarioTest.Events.class)
class TripWriteScenarioTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository users;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private PlaceRepository places;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EventLog eventLog;

    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;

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
        EventLog tripWriteScenarioEvents() {
            return new EventLog();
        }
    }

    private record Fixture(User owner, User editor, User stranger, Trip trip, List<Itinerary> days, List<TripPlace> placesOfDay1) {
    }

    private record Reply(int status, String body, String version) {
    }

    private final Map<String, String> names = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void clearNames() {
        names.clear();
    }

    @Test
    void S1_장소_추가_수정_순서_삭제_이름_날짜를_차례로_부르면_응답_버전_기록_알림이_예전과_같다() throws Exception {
        Fixture f = fixture();
        String googleId = "s1-" + UUID.randomUUID();
        places.save(new Place(googleId, "새 카페", "cafe", 4.0, 3, null, 33.45, 126.55, "제주"));
        names.put("google:" + googleId, "{google}");
        List<String> transcript = new ArrayList<>();

        Reply add = call(f.editor(), post("/api/trips/" + f.trip().getId() + "/days/1/places")
                .content("{\"googlePlaceId\":\"" + googleId + "\"}"));
        Long added = tripPlaces.findByItineraryOrderByVisitOrder(f.days().get(0)).stream()
                .filter(p -> googleId.equals(p.getGooglePlaceId())).findFirst().orElseThrow().getId();
        names.put("place:" + added, "{new}");
        transcript.add(line("장소 추가", add));
        transcript.add(line("메모", call(f.editor(), patch("/api/trip-places/" + added + "/details")
                .content("{\"memo\":\"메모\",\"visitStartTime\":\"15:00\"}"))));
        transcript.add(line("순서", call(f.editor(), patch("/api/trip-places/" + added + "/order")
                .content("{\"direction\":\"UP\"}"))));
        transcript.add(line("삭제", call(f.editor(), delete("/api/trip-places/" + f.placesOfDay1().get(0).getId()))));
        transcript.add(line("이름", call(f.editor(), patch("/api/trips/" + f.trip().getId() + "/title")
                .content("{\"title\":\"바꾼 이름\"}"))));
        transcript.add(line("날짜", call(f.editor(), patch("/api/trips/" + f.trip().getId() + "/dates")
                .content("{\"startDate\":\"2027-04-02\"}"))));

        long tripId = f.trip().getId();
        for (Map<String, Object> row : jdbc.queryForList(
                "select actor_id, type, summary from trip_activity where trip_id=? order by id", tripId)) {
            transcript.add("기록 " + name(String.valueOf(row.get("actor_id"))) + " " + row.get("type") + " " + row.get("summary"));
        }
        for (TripChangedEvent e : eventLog.of(tripId)) {
            transcript.add("알림 v" + e.version() + " " + name(String.valueOf(e.actorId())) + " " + e.actorName()
                    + " " + e.type() + " " + e.summary());
        }
        Path out = Path.of("build/reports/trip-write-s1-" + getClass().getSimpleName() + ".txt");
        Files.createDirectories(out.getParent());
        Files.write(out, transcript);

        assertThat(transcript).filteredOn(s -> !s.startsWith("기록") && !s.startsWith("알림"))
                .extracting(s -> s.substring(0, s.indexOf(" | ")))
                .containsExactly("장소 추가 200 v1", "메모 200 v2", "순서 200 v3", "삭제 204 v4", "이름 200 v5", "날짜 200 v6");
        assertThat(transcript).filteredOn(s -> s.startsWith("기록")).containsExactly(
                "기록 {editor} PLACE_ADDED 장소를 추가했어요",
                "기록 {editor} PLACE_DETAILS 장소 정보를 바꿨어요",
                "기록 {editor} PLACE_ORDER 방문 순서를 바꿨어요",
                "기록 {editor} PLACE_REMOVED 장소를 지웠어요",
                "기록 {editor} TRIP_TITLE 여행 이름을 바꿨어요",
                "기록 {editor} TRIP_DATES 여행 날짜를 바꿨어요");
        assertThat(transcript).filteredOn(s -> s.startsWith("알림")).containsExactly(
                "알림 v1 {editor} 친구 PLACE_ADDED 장소를 추가했어요",
                "알림 v2 {editor} 친구 PLACE_DETAILS 장소 정보를 바꿨어요",
                "알림 v3 {editor} 친구 PLACE_ORDER 방문 순서를 바꿨어요",
                "알림 v4 {editor} 친구 PLACE_REMOVED 장소를 지웠어요",
                "알림 v5 {editor} 친구 TRIP_TITLE 여행 이름을 바꿨어요",
                "알림 v6 {editor} 친구 TRIP_DATES 여행 날짜를 바꿨어요");
        // 날짜·이름 응답 본문은 여행 상세(GET)와 같고 오른 버전을 싣는다.
        assertThat(transcript.get(5)).contains("\"title\":\"바꾼 이름\"", "\"startDate\":\"2027-04-02\"", "\"version\":6");
    }

    @Test
    void 변경_기록은_여행마다_최근_100개만_남고_새_기록이_남는다() throws Exception {
        Fixture f = fixture();
        long tripId = f.trip().getId();
        for (int i = 0; i < 100; i++) {
            jdbc.update("insert into trip_activity (trip_id, actor_id, type, summary, created_at) values (?, ?, 'OLD', ?, current_timestamp)",
                    tripId, f.owner().getId(), "옛 기록 " + i);
        }
        Long newestOld = jdbc.queryForObject("select max(id) from trip_activity where trip_id=?", Long.class, tripId);
        Long oldest = jdbc.queryForObject("select min(id) from trip_activity where trip_id=?", Long.class, tripId);

        assertThat(call(f.editor(), patch("/api/trip-places/" + f.placesOfDay1().get(1).getId() + "/details")
                .content("{\"memo\":\"백한 번째\"}")).status()).isEqualTo(200);

        assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class, tripId)).isEqualTo(100);
        assertThat(jdbc.queryForObject("select count(*) from trip_activity where id=?", Integer.class, oldest)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from trip_activity where id=?", Integer.class, newestOld)).isOne();
        assertThat(jdbc.queryForObject("select type from trip_activity where trip_id=? order by id desc limit 1", String.class, tripId))
                .isEqualTo("PLACE_DETAILS");
    }

    @Test
    void S2_두_멤버가_같은_버전으로_고치면_하나만_성공하고_진_쪽은_409와_최신_여행을_받는다() throws Exception {
        Fixture f = fixture();
        long tripId = f.trip().getId();
        String ifMatch = "\"" + trips.findById(tripId).orElseThrow().getVersion() + "\"";

        Reply first = call(f.owner(), patch("/api/trip-places/" + f.placesOfDay1().get(1).getId() + "/details")
                .header("If-Match", ifMatch).content("{\"memo\":\"주인 메모\"}"));
        Reply second = call(f.editor(), patch("/api/trips/" + tripId + "/title")
                .header("If-Match", ifMatch).content("{\"title\":\"친구 이름\"}"));

        assertThat(first.status()).isEqualTo(200);
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.body()).contains("VERSION_CONFLICT", "\"version\":1", "\"title\":\"제주\"");
        assertThat(jdbc.queryForList("select type from trip_activity where trip_id=?", String.class, tripId))
                .containsExactly("PLACE_DETAILS");
        assertThat(eventLog.of(tripId)).extracting(TripChangedEvent::type).containsExactly("PLACE_DETAILS");
        assertThat(trips.findById(tripId).orElseThrow().getTitle()).isEqualTo("제주");
    }

    @Test
    void S2_두_멤버가_같은_여행을_동시에_고치면_성공한_것만_기록과_알림이_남고_진_쪽은_409와_최신_여행이다() throws Exception {
        int conflicts = 0;
        for (int round = 0; round < 10; round++) {
            Fixture f = fixture();
            long tripId = f.trip().getId();
            List<Reply> replies = race(List.of(
                    () -> call(f.owner(), patch("/api/trip-places/" + f.placesOfDay1().get(1).getId() + "/details")
                            .content("{\"memo\":\"주인\"}")),
                    () -> call(f.editor(), patch("/api/trip-places/" + f.placesOfDay1().get(2).getId() + "/order")
                            .content("{\"direction\":\"UP\"}"))));
            long ok = replies.stream().filter(r -> r.status() == 200).count();
            assertThat(replies).extracting(Reply::status).allMatch(s -> s == 200 || s == 409);
            assertThat(ok).isGreaterThanOrEqualTo(1);
            long version = trips.findById(tripId).orElseThrow().getVersion();
            assertThat(version).isEqualTo(ok);
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Long.class, tripId)).isEqualTo(ok);
            assertThat(eventLog.of(tripId)).hasSize((int) ok);
            for (Reply r : replies) {
                if (r.status() == 409) {
                    conflicts++;
                    assertThat(r.body()).contains("VERSION_CONFLICT", "\"version\":" + version);
                }
            }
        }
        System.out.println("[S2] 동시 10판 중 409 " + conflicts + "번");
    }

    @Test
    void S3_멤버가_아닌_사용자가_고치면_예전과_같은_403으로_거절되고_바뀐_것이_없다() throws Exception {
        Fixture f = fixture();
        long tripId = f.trip().getId();
        TripPlace target = f.placesOfDay1().get(1);
        String googleId = "s3-" + UUID.randomUUID();
        places.save(new Place(googleId, "남의 카페", "cafe", 4.0, 3, null, 33.45, 126.55, "제주"));
        List<MockHttpServletRequestBuilder> requests = List.of(
                patch("/api/trip-places/" + target.getId() + "/details").content("{\"memo\":\"남\"}"),
                patch("/api/trip-places/" + target.getId() + "/order").content("{\"direction\":\"UP\"}"),
                delete("/api/trip-places/" + target.getId()),
                post("/api/trip-places/" + target.getId() + "/replace").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trip-places/insert").content("{\"afterTripPlaceId\":" + target.getId() + ",\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/1/places").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/9/places").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/1/optimize-route"),
                post("/api/trips/" + tripId + "/days/1/restore").content("{\"places\":[]}"),
                patch("/api/trips/" + tripId + "/title").content("{\"title\":\"남\"}"),
                patch("/api/trips/" + tripId + "/dates").content("{\"startDate\":\"2027-04-02\"}"),
                delete("/api/trips/" + tripId));
        for (MockHttpServletRequestBuilder request : requests) {
            Reply reply = call(f.stranger(), request);
            assertThat(reply.status()).as(reply.body()).isEqualTo(403);
            assertThat(reply.body()).contains("TRIP_MEMBER_REQUIRED");
        }
        Trip after = trips.findById(tripId).orElseThrow();
        assertThat(after.getVersion()).isZero();
        assertThat(after.getTitle()).isEqualTo("제주");
        assertThat(tripPlaces.findByItineraryOrderByVisitOrder(f.days().get(0))).extracting(TripPlace::getId, TripPlace::getVisitOrder,
                TripPlace::getMemo).containsExactlyElementsOf(f.placesOfDay1().stream()
                .map(p -> org.assertj.core.groups.Tuple.tuple(p.getId(), p.getVisitOrder(), p.getMemo())).toList());
        assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class, tripId)).isZero();
        assertThat(eventLog.of(tripId)).isEmpty();
    }

    /**
     * 서버가 기억하는 사용자(ADR 0036)의 행과 멤버 행이 탈퇴가 아닌 다른 경로로 지워진 뒤 같은 토큰으로 고치면 #714 전처럼 401이다(#720).
     * 쓰기 API는 사용자 행을 따로 읽지 않으므로(ADR 0082) 멤버 확인이 실패했을 때만 사용자가 있는지 본다.
     */
    @Test
    void 기억된_사용자의_행과_멤버_행을_지운_뒤_고치면_401이고_바뀐_것이_없다() throws Exception {
        Fixture f = fixture();
        long tripId = f.trip().getId();
        TripPlace target = f.placesOfDay1().get(1);
        String googleId = "gone-" + UUID.randomUUID();
        places.save(new Place(googleId, "지운 사람 카페", "cafe", 4.0, 3, null, 33.45, 126.55, "제주"));
        // 한 번 요청해 서버가 사용자를 기억하게 한다.
        assertThat(call(f.editor(), get("/api/trips")).status())
                .isEqualTo(200);
        jdbc.update("delete from trip_members where user_id=?", f.editor().getId());
        jdbc.update("delete from users where id=?", f.editor().getId());

        List<MockHttpServletRequestBuilder> requests = List.of(
                patch("/api/trip-places/" + target.getId() + "/details").content("{\"memo\":\"지운 사람\"}"),
                patch("/api/trip-places/" + target.getId() + "/order").content("{\"direction\":\"UP\"}"),
                delete("/api/trip-places/" + target.getId()),
                post("/api/trip-places/" + target.getId() + "/replace").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trip-places/insert").content("{\"afterTripPlaceId\":" + target.getId() + ",\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/1/places").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/9/places").content("{\"googlePlaceId\":\"" + googleId + "\"}"),
                post("/api/trips/" + tripId + "/days/1/video-places").content("{\"savedPlaceId\":1}"),
                post("/api/trips/" + tripId + "/days/1/optimize-route"),
                post("/api/trips/" + tripId + "/days/1/restore").content("{\"places\":[]}"),
                patch("/api/trips/" + tripId + "/title").content("{\"title\":\"지운 사람\"}"),
                patch("/api/trips/" + tripId + "/dates").content("{\"startDate\":\"2027-04-02\"}"),
                delete("/api/trips/" + tripId));
        for (MockHttpServletRequestBuilder request : requests) {
            Reply reply = call(f.editor(), request);
            assertThat(reply.status()).as(request.toString() + " " + reply.body()).isEqualTo(401);
        }
        Trip after = trips.findById(tripId).orElseThrow();
        assertThat(after.getVersion()).isZero();
        assertThat(after.getTitle()).isEqualTo("제주");
        assertThat(after.getStartDate()).isEqualTo(LocalDate.of(2027, 3, 1));
        assertThat(tripPlaces.findByItineraryOrderByVisitOrder(f.days().get(0))).extracting(TripPlace::getId, TripPlace::getVisitOrder,
                TripPlace::getMemo, TripPlace::getPlaceName).containsExactlyElementsOf(f.placesOfDay1().stream()
                .map(p -> org.assertj.core.groups.Tuple.tuple(p.getId(), p.getVisitOrder(), p.getMemo(), p.getPlaceName())).toList());
        assertThat(jdbc.queryForObject("select count(*) from trip_places tp join itineraries i on i.id = tp.itinerary_id where i.trip_id=?",
                Integer.class, tripId)).isEqualTo(6);
        assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class, tripId)).isZero();
        assertThat(eventLog.of(tripId)).isEmpty();
    }

    @Test
    void 멤버가_없는_일차나_장소를_고치면_예전과_같이_404다() throws Exception {
        Fixture f = fixture();
        long tripId = f.trip().getId();
        assertThat(call(f.editor(), post("/api/trips/" + tripId + "/days/9/optimize-route")).status()).isEqualTo(404);
        assertThat(call(f.editor(), post("/api/trips/" + tripId + "/days/9/restore").content("{\"places\":[]}")).status()).isEqualTo(404);
        assertThat(call(f.editor(), patch("/api/trip-places/987654321/order").content("{\"direction\":\"UP\"}")).status()).isEqualTo(404);
        assertThat(call(f.editor(), patch("/api/trip-places/987654321/details").content("{\"memo\":\"x\"}")).status()).isEqualTo(404);
        assertThat(call(f.editor(), patch("/api/trips/987654321/dates").content("{\"startDate\":\"2027-04-02\"}")).status()).isEqualTo(404);
        assertThat(call(f.owner(), delete("/api/trips/987654321")).status()).isEqualTo(404);
        // 멤버이지만 주인이 아니면 삭제는 예전과 같이 403 OWNER_REQUIRED.
        Reply notOwner = call(f.editor(), delete("/api/trips/" + tripId));
        assertThat(notOwner.status()).isEqualTo(403);
        assertThat(notOwner.body()).contains("TRIP_OWNER_REQUIRED");
    }

    private interface Call {
        Reply run() throws Exception;
    }

    private List<Reply> race(List<Call> calls) throws Exception {
        CountDownLatch ready = new CountDownLatch(calls.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Reply>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            for (Call call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("출발 신호를 받지 못했다");
                    return call.run();
                }));
            }
            ready.await();
            go.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) {
                replies.add(future.get(30, TimeUnit.SECONDS));
            }
            return replies;
        }
    }

    private Reply call(User user, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request
                        .header("Authorization", "Bearer " + jwtService.issue(user))
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn().getResponse();
        return new Reply(response.getStatus(), response.getContentAsString(), response.getHeader("X-Trip-Version"));
    }

    private String line(String label, Reply reply) throws Exception {
        String body = reply.body().isEmpty() ? "" : normalize(json.readTree(reply.body())).toString();
        for (Map.Entry<String, String> e : names.entrySet()) {
            if (e.getKey().startsWith("google:")) body = body.replace(e.getKey().substring(7), e.getValue());
        }
        return label + " " + reply.status() + " v" + reply.version() + " | " + body;
    }

    private String name(String id) {
        return names.getOrDefault("user:" + id, id);
    }

    /** id는 표마다 1부터라 값만으로는 겹친다. 여행(title)·일차(day)·장소(placeName) 문맥으로 이름을 붙인다. */
    private JsonNode normalize(JsonNode node) {
        if (node instanceof ObjectNode object) {
            String kind = object.has("placeName") ? "place" : object.has("day") ? "day" : object.has("title") ? "trip" : null;
            if (kind != null && object.has("id") && object.get("id").isNumber()) {
                String id = object.get("id").asText();
                object.put("id", names.getOrDefault(kind + ":" + id, id));
            }
            object.properties().forEach(e -> normalize(e.getValue()));
        } else if (node.isArray()) {
            node.forEach(this::normalize);
        }
        return node;
    }

    private Fixture fixture() {
        String key = UUID.randomUUID().toString();
        User owner = users.save(new User("google", "sc-owner-" + key, "주인", null));
        User editor = users.save(new User("google", "sc-editor-" + key, "친구", null));
        User stranger = users.save(new User("google", "sc-stranger-" + key, "남", null));
        LocalDate start = LocalDate.of(2027, 3, 1);
        Trip trip = new Trip(owner, "제주", start, start.plusDays(1));
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        trip = trips.saveAndFlush(trip);
        names.put("trip:" + trip.getId(), "{trip}");
        names.put("user:" + owner.getId(), "{owner}");
        names.put("user:" + editor.getId(), "{editor}");
        List<Itinerary> days = new ArrayList<>();
        List<TripPlace> day1 = new ArrayList<>();
        for (int d = 1; d <= 2; d++) {
            Itinerary itinerary = itineraries.save(new Itinerary(trip, d, start.plusDays(d - 1)));
            names.put("day:" + itinerary.getId(), "{day" + d + "}");
            days.add(itinerary);
            for (int v = 1; v <= 3; v++) {
                TripPlace place = new TripPlace(itinerary, d + "일차 장소" + v, "제주", "cafe",
                        33.4 + v * 0.01, 126.5 + v * 0.01, null, "제주시", v, PlaceSource.NORMAL, null);
                place.applyDetails(LocalTime.of(8 + v * 2, 0), LocalTime.of(9 + v * 2, 0), null, null);
                place = tripPlaces.saveAndFlush(place);
                names.put("place:" + place.getId(), "{d" + d + "p" + v + "}");
                if (d == 1) day1.add(place);
            }
        }
        return new Fixture(owner, editor, stranger, trip, days, day1);
    }
}

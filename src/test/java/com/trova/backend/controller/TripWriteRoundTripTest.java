package com.trova.backend.controller;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Place;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.recommendation.PlaceEmbeddingService;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.DbRoundTrips;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 여행 쓰기 API마다 요청 하나가 DB를 몇 번 오가는지 센다(#714). 문장 실행과 COMMIT을 한 번씩 센다(DbRoundTrips).
 * 여행은 운영 평균에 가깝게 3일 × 하루 4곳, 멤버 2명(주인 + 친구)이고, 친구가 고친다.
 * 임베딩 확인(PlaceEmbeddingService)은 이 시험 밖이라 막아 두었다 — 운영에서는 장소 추가·끼워 넣기·교체에 조회 1번이 더 든다.
 * 왕복 수가 다시 늘면 상한 검사에서 실패한다. 표는 build/reports/trip-write-roundtrips.md에 남긴다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(DbRoundTrips.Config.class)
class TripWriteRoundTripTest {

    private static final int DAYS = 3;
    private static final int PLACES_PER_DAY = 4;
    // DB 종류(h2, postgresql)마다 API별로 센 SQL 차례.
    private static final Map<String, Map<String, List<String>>> MEASURED = new LinkedHashMap<>();

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository users;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private PlaceRepository places;
    @Autowired private ProcessingJobRepository jobs;
    @Autowired private SavedPlaceRepository savedPlaces;
    @Autowired private javax.sql.DataSource dataSource;

    @MockitoBean private PlaceEmbeddingService placeEmbeddingService;

    private record Fixture(User owner, User editor, Trip trip, List<List<TripPlace>> days) {
        TripPlace place(int day, int visit) {
            return days.get(day - 1).get(visit - 1);
        }
    }

    // 요청 하나의 왕복 상한(#714에서 줄인 값). 늘면 실패한다. 고치기 전 값은 ADR 0082 표에 있다.
    private static final Map<String, Integer> CEILING = Map.ofEntries(
            Map.entry("PATCH /api/trip-places/{id}/details", 5),
            Map.entry("PATCH /api/trip-places/{id}/order", 8),
            Map.entry("POST /api/trips/{tripId}/days/{day}/places", 8),
            Map.entry("POST /api/trip-places/insert", 9),
            Map.entry("POST /api/trip-places/{id}/replace", 8),
            Map.entry("DELETE /api/trip-places/{id}", 6),
            Map.entry("POST /api/trips/{tripId}/days/{day}/video-places", 7),
            Map.entry("POST /api/trips/{tripId}/days/{day}/optimize-route", 9),
            Map.entry("POST /api/trips/{tripId}/days/{day}/restore", 9),
            Map.entry("PATCH /api/trips/{id}/dates", 9),
            Map.entry("PATCH /api/trips/{id}/title", 5),
            Map.entry("DELETE /api/trips/{id}", 10),
            Map.entry("POST /api/trips", 7));

    @Test
    void 장소_메모_고치기() throws Exception {
        Fixture f = fixture();
        measure("PATCH /api/trip-places/{id}/details", f.editor(),
                patch("/api/trip-places/" + f.place(1, 2).getId() + "/details").content("{\"memo\":\"메모\"}"), 200);
    }

    @Test
    void 장소_순서_바꾸기() throws Exception {
        Fixture f = fixture();
        measure("PATCH /api/trip-places/{id}/order", f.editor(),
                patch("/api/trip-places/" + f.place(1, 2).getId() + "/order").content("{\"direction\":\"UP\"}"), 200);
    }

    @Test
    void 일차_끝에_장소_추가() throws Exception {
        Fixture f = fixture();
        String googleId = catalog();
        measure("POST /api/trips/{tripId}/days/{day}/places", f.editor(),
                post("/api/trips/" + f.trip().getId() + "/days/2/places").content("{\"googlePlaceId\":\"" + googleId + "\"}"), 200);
    }

    @Test
    void 장소_뒤에_끼워_넣기() throws Exception {
        Fixture f = fixture();
        String googleId = catalog();
        measure("POST /api/trip-places/insert", f.editor(), post("/api/trip-places/insert")
                .content("{\"afterTripPlaceId\":" + f.place(1, 2).getId() + ",\"googlePlaceId\":\"" + googleId + "\"}"), 200);
    }

    @Test
    void 장소_교체() throws Exception {
        Fixture f = fixture();
        String googleId = catalog();
        measure("POST /api/trip-places/{id}/replace", f.editor(),
                post("/api/trip-places/" + f.place(1, 2).getId() + "/replace").content("{\"googlePlaceId\":\"" + googleId + "\"}"), 200);
    }

    @Test
    void 장소_지우기() throws Exception {
        Fixture f = fixture();
        measure("DELETE /api/trip-places/{id}", f.editor(), delete("/api/trip-places/" + f.place(1, 2).getId()), 204);
    }

    @Test
    void 영상_장소_담기() throws Exception {
        Fixture f = fixture();
        ProcessingJob job = jobs.save(new ProcessingJob(f.editor(), "https://youtu.be/rt-" + UUID.randomUUID(), SourcePlatform.YOUTUBE));
        SavedPlace saved = savedPlaces.save(new SavedPlace(job, f.editor(), "영상 장소", "제주", "cafe", 33.9, 126.9));
        measure("POST /api/trips/{tripId}/days/{day}/video-places", f.editor(),
                post("/api/trips/" + f.trip().getId() + "/days/2/video-places").content("{\"savedPlaceId\":" + saved.getId() + "}"), 200);
    }

    @Test
    void 동선_다듬기() throws Exception {
        Fixture f = fixture();
        measure("POST /api/trips/{tripId}/days/{day}/optimize-route", f.editor(),
                post("/api/trips/" + f.trip().getId() + "/days/1/optimize-route"), 200);
    }

    @Test
    void 동선_되돌리기() throws Exception {
        Fixture f = fixture();
        StringBuilder body = new StringBuilder("{\"places\":[");
        List<TripPlace> day = new ArrayList<>(f.days().get(0));
        java.util.Collections.reverse(day);
        for (int i = 0; i < day.size(); i++) {
            if (i > 0) body.append(',');
            body.append("{\"id\":").append(day.get(i).getId())
                    .append(",\"visitStartTime\":\"").append(LocalTime.of(9 + i * 2, 0))
                    .append("\",\"visitEndTime\":\"").append(LocalTime.of(10 + i * 2, 0)).append("\"}");
        }
        body.append("]}");
        measure("POST /api/trips/{tripId}/days/{day}/restore", f.editor(),
                post("/api/trips/" + f.trip().getId() + "/days/1/restore").content(body.toString()), 200);
    }

    @Test
    void 여행_날짜_바꾸기() throws Exception {
        Fixture f = fixture();
        measure("PATCH /api/trips/{id}/dates", f.editor(),
                patch("/api/trips/" + f.trip().getId() + "/dates").content("{\"startDate\":\"2027-04-02\"}"), 200);
    }

    @Test
    void 여행_이름_바꾸기() throws Exception {
        Fixture f = fixture();
        measure("PATCH /api/trips/{id}/title", f.editor(),
                patch("/api/trips/" + f.trip().getId() + "/title").content("{\"title\":\"바꾼 이름\"}"), 200);
    }

    @Test
    void 여행_지우기() throws Exception {
        Fixture f = fixture();
        measure("DELETE /api/trips/{id}", f.owner(), delete("/api/trips/" + f.trip().getId()), 204);
    }

    @Test
    void 여행_만들기() throws Exception {
        User owner = users.save(new User("google", "rt-new-" + UUID.randomUUID(), "새 주인", null));
        measure("POST /api/trips", owner, post("/api/trips")
                .content("{\"title\":\"새 여행\",\"startDate\":\"2027-05-01\",\"endDate\":\"2027-05-03\"}"), 200);
    }

    @AfterAll
    static void report() throws Exception {
        synchronized (MEASURED) {
            for (Map.Entry<String, Map<String, List<String>>> db : MEASURED.entrySet()) {
                List<String> lines = new ArrayList<>();
                lines.add("| API | 왕복 | SQL 차례 |");
                lines.add("|---|---:|---|");
                db.getValue().forEach((api, trips) -> lines.add("| `" + api + "` | " + trips.size() + " | "
                        + String.join("<br>", trips.stream().map(s -> s.replace("|", "\\|")).toList()) + " |"));
                Path out = Path.of("build/reports/trip-write-roundtrips-" + db.getKey() + ".md");
                Files.createDirectories(out.getParent());
                Files.write(out, lines);
            }
        }
    }

    private void measure(String api, User actor, MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        String bearer = "Bearer " + jwtService.issue(actor);
        // 사용자 확인 캐시 등 처음 한 번만 드는 조회를 빼고 센다.
        mockMvc.perform(get("/api/trips").header("Authorization", bearer));
        List<String> trips = DbRoundTrips.start();
        int status;
        try {
            status = mockMvc.perform(request.header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON))
                    .andReturn().getResponse().getStatus();
        } finally {
            DbRoundTrips.stop();
        }
        assertThat(status).as(api).isEqualTo(expectedStatus);
        String db;
        try (java.sql.Connection connection = dataSource.getConnection()) {
            db = connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT);
        }
        synchronized (MEASURED) {
            MEASURED.computeIfAbsent(db, ignored -> new LinkedHashMap<>()).put(api, List.copyOf(trips));
        }
        System.out.println("[왕복] " + db + " " + api + " = " + trips.size());
        trips.forEach(sql -> System.out.println("    " + sql));
        assertThat(trips.size()).as(api + " 왕복 수 " + trips).isLessThanOrEqualTo(CEILING.get(api));
    }

    private String catalog() {
        String googleId = "rt-" + UUID.randomUUID();
        places.save(new Place(googleId, "새 카페", "cafe", 4.0, 3, null, 33.45, 126.55, "제주"));
        return googleId;
    }

    private Fixture fixture() {
        String key = UUID.randomUUID().toString();
        User owner = users.save(new User("google", "rt-owner-" + key, "주인", null));
        User editor = users.save(new User("google", "rt-editor-" + key, "친구", null));
        LocalDate start = LocalDate.of(2027, 3, 1);
        Trip trip = new Trip(owner, "제주", start, start.plusDays(DAYS - 1));
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        trip = trips.saveAndFlush(trip);
        List<List<TripPlace>> days = new ArrayList<>();
        for (int d = 1; d <= DAYS; d++) {
            Itinerary itinerary = itineraries.save(new Itinerary(trip, d, start.plusDays(d - 1)));
            List<TripPlace> day = new ArrayList<>();
            for (int v = 1; v <= PLACES_PER_DAY; v++) {
                TripPlace place = new TripPlace(itinerary, d + "일차 장소" + v, "제주", v == 2 ? "restaurant" : "cafe",
                        33.4 + v * 0.01 * (v % 2 == 0 ? 3 : 1), 126.5 + v * 0.01, null, "제주", v, PlaceSource.NORMAL, null);
                place.applyDetails(LocalTime.of(9 + v * 2, 0), LocalTime.of(10 + v * 2, 0), null, null);
                day.add(tripPlaces.saveAndFlush(place));
            }
            days.add(day);
        }
        return new Fixture(owner, editor, trip, days);
    }
}

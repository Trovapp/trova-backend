package com.trova.backend.controller;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.support.DbRoundTrips;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 여행 목록(GET /api/trips) 응답을 고치기 전 그대로 붙잡는다(#739). 쿼리를 바꿔도 JSON이 순서까지 같아야 한다.
 * 멤버 1명·4명·10명인 여행, 멤버가 나간 여행(목록을 통째로 다시 쓴 여행), 만든 시각이 같은 여행, 남의 여행을 한 사용자가 연다.
 * 고치기 전 SQL은 select distinct라 PostgreSQL이 모든 열로 정렬해 멤버 차례가 (들어온 시각, 역할, 사용자 ID)가 된다.
 * 그래서 멤버를 사용자 ID와 다른 차례로 넣고, 들어온 시각이 다른 여행과 모두 같은 여행(역할·사용자 ID로 가름)을 함께 둔다.
 * ID는 이름표로 바꿔 비교한다. 기대 JSON은 고치기 전 코드로 만든 src/test/resources/trip-list/response-before.json이다.
 * PostgreSQL에서도 같은 파일과 비교한다(TripListResponseSnapshotPostgresTest).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(DbRoundTrips.Config.class)
class TripListResponseSnapshotTest {

    static final Path EXPECTED = Path.of("src/test/resources/trip-list/response-before.json");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final LocalDateTime SAME_TIME = LocalDateTime.of(2026, 12, 1, 9, 0);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository users;
    @Autowired private TripRepository trips;
    @Autowired private ItineraryRepository itineraries;
    @Autowired private TripPlaceRepository tripPlaces;
    @Autowired private TransactionTemplate transactions;

    @Test
    void 멤버_수가_다른_여행_목록의_응답이_고치기_전과_순서까지_같다() throws Exception {
        Map<String, String> labels = new HashMap<>();
        User viewer = seed(labels);
        List<String> sql = DbRoundTrips.start();
        String body;
        try {
            body = mockMvc.perform(get("/api/trips").header("Authorization", "Bearer " + jwtService.issue(viewer)))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        } finally {
            DbRoundTrips.stop();
        }
        String actual = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(normalize(JSON.readTree(body), labels))
                .replace("\r\n", "\n");
        System.out.println("[#739] 여행 목록 SQL 왕복 " + sql.size() + ": " + sql);
        if ("1".equals(System.getenv("TRIP_LIST_WRITE_SNAPSHOT"))) {
            Files.createDirectories(EXPECTED.getParent());
            Files.writeString(EXPECTED, actual + "\n", StandardCharsets.UTF_8);
        }
        assertThat(actual + "\n").isEqualTo(Files.readString(EXPECTED, StandardCharsets.UTF_8).replace("\r\n", "\n"));
        // 사용자 확인은 메모리(ADR 0036), 여행+멤버 1번, 지역 1번. 고친 뒤에도 늘지 않는다.
        assertThat(sql).hasSizeLessThanOrEqualTo(3);
    }

    /** 보는 사람 하나와 여행 여섯 개(보는 사람이 멤버인 것 다섯, 아닌 것 하나). 레이블은 ID를 이름표로 바꿀 때 쓴다. */
    private User seed(Map<String, String> labels) {
        String key = UUID.randomUUID().toString().substring(0, 8);
        User viewer = user(labels, key, "viewer", "보는사람", "https://example.com/v.jpg");
        User owner1 = user(labels, key, "owner1", "주인1", null);
        User owner2 = user(labels, key, "owner2", "주인2", "https://example.com/o2.jpg");
        List<User> friends = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            friends.add(user(labels, key, "f" + i, "친구" + i, i % 3 == 0 ? null : "https://example.com/f" + i + ".jpg"));
        }

        // 혼자인 여행(멤버 1명), 지역 셋.
        Trip solo = trip(labels, "solo", viewer, "혼자 여행", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 2), List.of(),
                LocalDateTime.of(2026, 11, 1, 10, 0), false);
        places(solo, 2, List.of("제주", "부산", "제주", "", "부산", "서울"));

        // 남이 주인이고 보는 사람이 셋째인 멤버 4명.
        Trip four = trip(labels, "four", owner1, "넷 여행", LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 3),
                List.of(friends.get(5), viewer, friends.get(2)), LocalDateTime.of(2026, 11, 5, 10, 0), false);
        places(four, 3, List.of("강릉", "속초", "속초", "강릉"));

        // 보는 사람이 주인인 멤버 10명, 사용자 ID 순서와 다른 차례로 넣었다.
        Trip ten = trip(labels, "ten", viewer, "열 여행", LocalDate.of(2027, 4, 1), null,
                List.of(friends.get(7), friends.get(2), friends.get(9), friends.get(0), friends.get(4),
                        friends.get(8), friends.get(1), friends.get(6), friends.get(3)), SAME_TIME, false);

        // 만든 시각이 ten과 같고(ID 내림차순으로 가름) 멤버 한 명이 나가 멤버 목록을 다시 쓴 여행.
        Trip left = trip(labels, "left", owner2, "나간 여행", null, null,
                List.of(friends.get(8), friends.get(1), viewer, friends.get(6), friends.get(3)), SAME_TIME, true);
        transactions.executeWithoutResult(status -> {
            Trip t = trips.findById(left.getId()).orElseThrow();
            t.getMembers().removeIf(m -> m.getUser().getId().equals(friends.get(1).getId()));
        });
        // 나간 뒤에 들어온 멤버는 끝에 붙는다.
        transactions.executeWithoutResult(status -> {
            Trip t = trips.findById(left.getId()).orElseThrow();
            TripMember late = new TripMember(friends.get(0), TripMember.Role.EDITOR);
            ReflectionTestUtils.setField(late, "joinedAt", SAME_TIME.plusDays(1));
            t.getMembers().add(late);
        });
        places(left, 1, List.of("전주"));

        // 장소 없는 여행.
        trip(labels, "empty", viewer, "빈 여행", LocalDate.of(2027, 1, 10), LocalDate.of(2027, 1, 10), List.of(),
                LocalDateTime.of(2026, 10, 1, 8, 0), false);

        // 보는 사람이 멤버가 아닌 여행은 목록에 없다.
        trip(labels, "other", owner1, "남의 여행", null, null, List.of(friends.get(5)), LocalDateTime.of(2026, 12, 20, 8, 0), false);
        return viewer;
    }

    private User user(Map<String, String> labels, String key, String label, String nickname, String image) {
        User u = users.save(new User("google", "trip-list-" + key + "-" + label, nickname, image));
        labels.put("user:" + u.getId(), "user:" + label);
        return u;
    }

    private Trip trip(Map<String, String> labels, String label, User owner, String title, LocalDate start, LocalDate end,
                      List<User> editors, LocalDateTime createdAt, boolean sameJoinTime) {
        Trip trip = new Trip(owner, title, start, end);
        for (User editor : editors) {
            trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        }
        ReflectionTestUtils.setField(trip, "createdAt", createdAt);
        // 들어온 시각을 정해 둔다. sameJoinTime이면 모두 같게(그러면 차례는 역할, 사용자 ID), 아니면 넣은 차례대로 1분씩.
        for (int i = 0; i < trip.getMembers().size(); i++) {
            ReflectionTestUtils.setField(trip.getMembers().get(i), "joinedAt",
                    sameJoinTime ? createdAt : createdAt.plusMinutes(i));
        }
        Trip saved = trips.saveAndFlush(trip);
        labels.put("trip:" + saved.getId(), "trip:" + label);
        return saved;
    }

    private void places(Trip trip, int days, List<String> regions) {
        for (int d = 1; d <= days; d++) {
            Itinerary itinerary = itineraries.save(new Itinerary(trip, d, null));
            for (int i = 0; i < regions.size(); i++) {
                if (i % days == d - 1) {
                    tripPlaces.save(new TripPlace(itinerary, "장소" + i, regions.get(i), "cafe", 33.4, 126.5, null, null, i,
                            PlaceSource.NORMAL, null));
                }
            }
        }
    }

    /** 여행 ID와 사용자 ID를 이름표로 바꾼다. 다른 값과 필드 차례는 그대로 둔다. */
    static JsonNode normalize(JsonNode root, Map<String, String> labels) {
        ArrayNode out = JSON.createArrayNode();
        for (JsonNode trip : root) {
            ObjectNode copy = ((ObjectNode) trip).deepCopy();
            copy.put("id", labels.getOrDefault("trip:" + trip.get("id").asLong(), "?"));
            for (JsonNode member : copy.withArray("members")) {
                long id = member.get("userId").asLong();
                ((ObjectNode) member).put("userId", labels.getOrDefault("user:" + id, "?"));
            }
            out.add(copy);
        }
        return out;
    }
}

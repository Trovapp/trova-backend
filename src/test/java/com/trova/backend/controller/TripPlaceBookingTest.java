package com.trova.backend.controller;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.PlaceSource;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import com.trova.backend.events.TripChangedEvent;
import com.trova.backend.repository.ItineraryRepository;
import com.trova.backend.repository.TripPlaceRepository;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.service.TripChanges;
import com.trova.backend.service.TripService;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 여행 장소 "예약했어요" 표시(예약 연결 9절, 정책 P6)와 여행 장소 응답의 domestic. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@RecordApplicationEvents
class TripPlaceBookingTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TripRepository tripRepository;

    @Autowired
    private ItineraryRepository itineraryRepository;

    @Autowired
    private TripPlaceRepository tripPlaceRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TripService tripService;

    @Autowired
    private ApplicationEvents events;

    private ClientRegistration googleRegistration() {
        return ClientRegistration.withRegistrationId("google")
                .clientId("test-client-id")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .tokenUri("https://oauth2.googleapis.com/token")
                .userInfoUri("https://openidconnect.googleapis.com/v1/userinfo")
                .userNameAttributeName("sub")
                .build();
    }

    private RequestPostProcessor loginAs(String sub) {
        return oauth2Login()
                .clientRegistration(googleRegistration())
                .attributes(attrs -> {
                    attrs.put("sub", sub);
                    attrs.put("name", sub);
                    attrs.put("picture", "https://example.com/p.jpg");
                });
    }

    private record Setup(User owner, User editor, User other, Trip trip, TripPlace place) {
    }

    /** 주인·편집자 둘이 함께 편집하는 하루짜리 여행과 장소 하나. other는 같은 여행의 두 번째 편집자다. */
    private Setup setup(String prefix) {
        User owner = userRepository.save(new User("google", prefix + "-owner", "주인", null));
        User editor = userRepository.save(new User("google", prefix + "-editor", "민지", null));
        User other = userRepository.save(new User("google", prefix + "-other", "수아", null));
        LocalDate start = LocalDate.of(2027, 1, 10);
        Trip trip = tripRepository.save(new Trip(owner, "제주 여행", start, start));
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        trip.getMembers().add(new TripMember(other, TripMember.Role.EDITOR));
        tripRepository.saveAndFlush(trip);
        Itinerary day1 = itineraryRepository.save(new Itinerary(trip, 1, start));
        TripPlace place = tripPlaceRepository.save(new TripPlace(day1, "애월 숙소", "제주", "lodging",
                33.46, 126.31, null, "제주특별자치도 제주시 애월읍", 1, PlaceSource.NORMAL, null));
        return new Setup(owner, editor, other, trip, place);
    }

    private ResultActions patchDetails(TripPlace place, String sub, String body) throws Exception {
        return mockMvc.perform(patch("/api/trip-places/" + place.getId() + "/details")
                .with(loginAs(sub)).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private int activities(Trip trip, String type) {
        return jdbc.queryForObject("select count(*) from trip_activity where trip_id=? and type=?",
                Integer.class, trip.getId(), type);
    }

    @Test
    void 예약했어요를_누르면_시각과_체크한_사람이_저장되고_응답에_이름이_온다() throws Exception {
        Setup s = setup("bk1");

        patchDetails(s.place(), "bk1-editor", "{\"booked\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookedAt").isNotEmpty())
                .andExpect(jsonPath("$.bookedByUserId").value(s.editor().getId()))
                .andExpect(jsonPath("$.bookedByName").value("민지"))
                .andExpect(jsonPath("$.domestic").value(true));

        TripPlace saved = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
        assertThat(saved.getBookedAt()).isNotNull();
        assertThat(saved.getBookedByUserId()).isEqualTo(s.editor().getId());
        // 예약 표시만 바꿨으니 활동 기록은 예약 한 줄뿐이다.
        assertThat(activities(s.trip(), "PLACE_BOOKED")).isOne();
        assertThat(activities(s.trip(), "PLACE_DETAILS")).isZero();
    }

    @Test
    void 여행_상세에_예약_표시와_체크한_사람_이름이_내려간다() throws Exception {
        Setup s = setup("bk2");
        patchDetails(s.place(), "bk2-editor", "{\"booked\":true}").andExpect(status().isOk());
        tripPlaceRepository.flush();

        mockMvc.perform(get("/api/trips/" + s.trip().getId()).with(loginAs("bk2-owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].places[0].bookedAt").isNotEmpty())
                .andExpect(jsonPath("$.days[0].places[0].bookedByUserId").value(s.editor().getId()))
                .andExpect(jsonPath("$.days[0].places[0].bookedByName").value("민지"))
                .andExpect(jsonPath("$.days[0].places[0].domestic").value(true));
    }

    @Test
    void 예약하지_않은_장소는_예약_칸이_모두_null이다() throws Exception {
        Setup s = setup("bk3");

        mockMvc.perform(get("/api/trips/" + s.trip().getId()).with(loginAs("bk3-owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].places[0].bookedAt").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.days[0].places[0].bookedByUserId").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.days[0].places[0].bookedByName").value(Matchers.nullValue()));
    }

    @Test
    void 예전_앱_요청은_booked가_없어도_되고_예약_표시를_건드리지_않는다() throws Exception {
        Setup s = setup("bk4");
        patchDetails(s.place(), "bk4-editor", "{\"booked\":true}").andExpect(status().isOk());

        // 예전 앱은 booked 칸을 모른다. 다른 사람이 메모만 고쳐도 표시와 체크한 사람 이름이 그대로 남는다.
        patchDetails(s.place(), "bk4-other", "{\"memo\":\"체크인 3시\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memo").value("체크인 3시"))
                .andExpect(jsonPath("$.bookedByUserId").value(s.editor().getId()))
                .andExpect(jsonPath("$.bookedByName").value("민지"));

        TripPlace saved = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
        assertThat(saved.isBooked()).isTrue();
        assertThat(activities(s.trip(), "PLACE_DETAILS")).isOne();
    }

    @Test
    void 다른_편집자는_남의_예약_표시를_풀_수_없어_403과_문구를_받는다() throws Exception {
        Setup s = setup("bk5");
        patchDetails(s.place(), "bk5-editor", "{\"booked\":true}").andExpect(status().isOk());

        patchDetails(s.place(), "bk5-other", "{\"booked\":false,\"memo\":\"바꿈\"}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BOOKING_UNMARK_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("예약 표시는 예약한 사람이나 여행 주인만 풀 수 있어요."));

        TripPlace saved = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
        assertThat(saved.isBooked()).isTrue();
        assertThat(saved.getMemo()).isNull();
        assertThat(activities(s.trip(), "PLACE_UNBOOKED")).isZero();
    }

    @Test
    void 여행_주인은_편집자의_예약_표시를_풀_수_있다() throws Exception {
        Setup s = setup("bk6");
        patchDetails(s.place(), "bk6-editor", "{\"booked\":true}").andExpect(status().isOk());

        patchDetails(s.place(), "bk6-owner", "{\"booked\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookedAt").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.bookedByUserId").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.bookedByName").value(Matchers.nullValue()));

        assertThat(tripPlaceRepository.findById(s.place().getId()).orElseThrow().isBooked()).isFalse();
        assertThat(activities(s.trip(), "PLACE_UNBOOKED")).isOne();
    }

    @Test
    void 체크한_사람은_자기_예약_표시를_풀_수_있다() throws Exception {
        Setup s = setup("bk7");
        patchDetails(s.place(), "bk7-editor", "{\"booked\":true}").andExpect(status().isOk());

        patchDetails(s.place(), "bk7-editor", "{\"booked\":false}").andExpect(status().isOk());

        assertThat(tripPlaceRepository.findById(s.place().getId()).orElseThrow().isBooked()).isFalse();
    }

    @Test
    void 이미_예약된_장소에_다시_true를_보내도_처음_체크한_사람과_시각이_남는다() throws Exception {
        Setup s = setup("bk8");
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 9, 0);
        TripPlace place = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
        place.markBooked(s.editor().getId(), first);
        tripPlaceRepository.saveAndFlush(place);
        long before = versionBefore(s.trip());

        patchDetails(s.place(), "bk8-other", "{\"booked\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookedByUserId").value(s.editor().getId()))
                .andExpect(jsonPath("$.bookedByName").value("민지"));

        TripPlace saved = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
        assertThat(saved.getBookedAt()).isEqualTo(first);
        // 바뀐 것이 없으니 기록도, 여행 버전 증가(알림)도 없다.
        assertThat(allActivities(s.trip())).isZero();
        assertThat(tripVersion(s.trip())).isEqualTo(before);
    }

    @Test
    void 이미_풀린_장소에_false를_보내면_누구든_그대로_성공한다() throws Exception {
        Setup s = setup("bk9");
        long before = versionBefore(s.trip());

        patchDetails(s.place(), "bk9-other", "{\"booked\":false}").andExpect(status().isOk());

        assertThat(allActivities(s.trip())).isZero();
        assertThat(tripVersion(s.trip())).isEqualTo(before);
    }

    @Test
    void 정보와_예약을_한_요청에서_바꾸면_기록과_알림이_하나이고_여행_버전은_한_번_오른다() throws Exception {
        Setup s = setup("bk12");
        long before = versionBefore(s.trip());

        patchDetails(s.place(), "bk12-editor", "{\"memo\":\"체크인 3시\",\"booked\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memo").value("체크인 3시"))
                .andExpect(jsonPath("$.bookedByName").value("민지"));

        assertThat(allActivities(s.trip())).isOne();
        assertThat(jdbc.queryForObject("select summary from trip_activity where trip_id=? and type='PLACE_BOOKED'",
                String.class, s.trip().getId())).isEqualTo("장소 정보를 바꾸고 예약했다고 표시했어요");
        assertThat(tripVersion(s.trip())).isEqualTo(before + 1);
    }

    @Test
    void 여행_멤버가_아니면_예약_표시를_바꿀_수_없어_403이다() throws Exception {
        Setup s = setup("bk13");
        User outsider = userRepository.save(new User("google", "bk13-outsider", "남", null));
        // 다른 여행의 장소: bk13-editor는 이 여행의 멤버가 아니다.
        LocalDate start = LocalDate.of(2027, 2, 1);
        Trip otherTrip = tripRepository.save(new Trip(outsider, "부산 여행", start, start));
        Itinerary otherDay = itineraryRepository.save(new Itinerary(otherTrip, 1, start));
        TripPlace otherPlace = tripPlaceRepository.save(new TripPlace(otherDay, "해운대 숙소", "부산", "lodging",
                35.16, 129.16, null, "부산광역시 해운대구", 1, PlaceSource.NORMAL, null));

        patchDetails(s.place(), "bk13-outsider", "{\"booked\":true}").andExpect(status().isForbidden());
        patchDetails(otherPlace, "bk13-editor", "{\"booked\":true}").andExpect(status().isForbidden());

        assertThat(tripPlaceRepository.findById(s.place().getId()).orElseThrow().isBooked()).isFalse();
        assertThat(tripPlaceRepository.findById(otherPlace.getId()).orElseThrow().isBooked()).isFalse();
        assertThat(allActivities(s.trip())).isZero();
        assertThat(allActivities(otherTrip)).isZero();
    }

    @Test
    void 순서를_바꾼_응답에도_체크한_사람_이름이_온다() throws Exception {
        Setup s = setup("bk14");
        Itinerary day1 = itineraryRepository.findByTripAndDay(s.trip(), 1).orElseThrow();
        tripPlaceRepository.save(new TripPlace(day1, "협재 해변", "제주", "beach",
                33.39, 126.24, null, "제주특별자치도 제주시 한림읍", 2, PlaceSource.NORMAL, null));
        patchDetails(s.place(), "bk14-editor", "{\"booked\":true}").andExpect(status().isOk());
        tripPlaceRepository.flush();

        mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/order")
                        .with(loginAs("bk14-owner")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"direction\":\"DOWN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookedByUserId").value(s.editor().getId()))
                .andExpect(jsonPath("$.bookedByName").value("민지"));
    }

    @Test
    void 여행_이름을_바꾼_응답의_장소에도_체크한_사람_이름이_온다() throws Exception {
        Setup s = setup("bk15");
        patchDetails(s.place(), "bk15-editor", "{\"booked\":true}").andExpect(status().isOk());
        tripPlaceRepository.flush();

        mockMvc.perform(patch("/api/trips/" + s.trip().getId() + "/title")
                        .with(loginAs("bk15-owner")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"제주 겨울 여행\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].places[0].bookedByName").value("민지"));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 바뀐_것이_없는_요청도_200과_지금_여행_버전_헤더를_받고_버전과_알림은_그대로다() throws Exception {
        // 헤더는 커밋 뒤에 실리므로 테스트 트랜잭션 없이 실제로 커밋한다.
        Setup s = setup("bk16");
        try {
            String before = String.valueOf(tripVersion(s.trip()));
            events.clear();

            for (String body : new String[]{"{\"booked\":false}", "{}"}) {
                patchDetails(s.place(), "bk16-editor", body)
                        .andExpect(status().isOk())
                        .andExpect(header().string(TripChanges.VERSION_HEADER, before));
            }

            assertThat(String.valueOf(tripVersion(s.trip()))).isEqualTo(before);
            assertThat(allActivities(s.trip())).isZero();
            assertThat(events.stream(TripChangedEvent.class)).isEmpty();

            // 대조: 실제로 바꾸면 헤더가 한 칸 오르고 알림이 하나 나간다(기록기가 알림을 잡고 있다는 확인).
            patchDetails(s.place(), "bk16-editor", "{\"booked\":true}")
                    .andExpect(status().isOk())
                    .andExpect(header().string(TripChanges.VERSION_HEADER, String.valueOf(Long.parseLong(before) + 1)));
            assertThat(events.stream(TripChangedEvent.class)).hasSize(1);

            // 같은 상태 true를 다시 보내도 지금 버전(오른 값) 그대로다.
            String booked = String.valueOf(tripVersion(s.trip()));
            events.clear();
            patchDetails(s.place(), "bk16-other", "{\"booked\":true}")
                    .andExpect(status().isOk())
                    .andExpect(header().string(TripChanges.VERSION_HEADER, booked));
            assertThat(String.valueOf(tripVersion(s.trip()))).isEqualTo(booked);
            assertThat(events.stream(TripChangedEvent.class)).isEmpty();
        } finally {
            tripService.deleteTrip(s.owner(), s.trip().getId());
            userRepository.deleteAll(List.of(s.owner(), s.editor(), s.other()));
        }
    }

    private int allActivities(Trip trip) {
        return jdbc.queryForObject("select count(*) from trip_activity where trip_id=?", Integer.class, trip.getId());
    }

    private long versionBefore(Trip trip) {
        tripRepository.flush();
        return tripVersion(trip);
    }

    private long tripVersion(Trip trip) {
        tripRepository.flush();
        return tripRepository.findById(trip.getId()).orElseThrow().getVersion();
    }

    @Test
    void 오래된_버전으로_예약_표시를_바꾸면_409다() throws Exception {
        Setup s = setup("bk10");
        tripRepository.flush();
        patchDetails(s.place(), "bk10-editor", "{\"memo\":\"먼저\"}").andExpect(status().isOk());
        tripRepository.flush();

        mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details")
                        .with(loginAs("bk10-other")).header("If-Match", "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"booked\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        assertThat(tripPlaceRepository.findById(s.place().getId()).orElseThrow().isBooked()).isFalse();
    }

    @Test
    void 여행_장소_응답의_domestic은_해외면_false_모르면_null이다() throws Exception {
        Setup s = setup("bk11");
        Itinerary day1 = itineraryRepository.findByTripAndDay(s.trip(), 1).orElseThrow();
        tripPlaceRepository.save(new TripPlace(day1, "오사카성", "오사카", "tourist_attraction",
                34.6873, 135.5262, null, null, 2, PlaceSource.NORMAL, null));
        tripPlaceRepository.save(new TripPlace(day1, "어딘가", null, null,
                null, null, null, null, 3, PlaceSource.NORMAL, null));
        tripPlaceRepository.flush();

        mockMvc.perform(get("/api/trips/" + s.trip().getId()).with(loginAs("bk11-owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days[0].places[0].domestic").value(true))
                .andExpect(jsonPath("$.days[0].places[1].domestic").value(false))
                .andExpect(jsonPath("$.days[0].places[2].domestic").value(Matchers.nullValue()));
    }
}

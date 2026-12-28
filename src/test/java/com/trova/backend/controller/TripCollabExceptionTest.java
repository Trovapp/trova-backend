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
import com.trova.backend.service.TripChanges;
import com.trova.backend.service.TripService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 공유 여행의 예외 처리 점검(T100). 권한 오류 code, 삭제 중인 여행에 대한 요청, 지워진 일차, 동시 예약. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TripCollabExceptionTest {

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
    private TripService tripService;

    @Autowired
    private JdbcTemplate jdbc;

    // 삭제 경합 테스트가 변경 기록 직전에 삭제를 끼워 넣는다. 다른 테스트에서는 실제 동작 그대로다.
    @MockitoSpyBean
    private TripChanges tripChanges;

    @Autowired
    private PlatformTransactionManager transactionManager;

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

    private record Setup(User owner, User editor, User outsider, Trip trip, TripPlace place) {
    }

    /** 주인과 편집자가 함께 쓰는 하루짜리 여행과 장소 하나, 그리고 멤버가 아닌 사용자. */
    private Setup setup(String prefix) {
        User owner = userRepository.save(new User("google", prefix + "-owner", "주인", null));
        User editor = userRepository.save(new User("google", prefix + "-editor", "민지", null));
        User outsider = userRepository.save(new User("google", prefix + "-outsider", "남", null));
        LocalDate start = LocalDate.of(2027, 2, 1);
        Trip trip = tripRepository.save(new Trip(owner, "부산 여행", start, start));
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        tripRepository.saveAndFlush(trip);
        Itinerary day1 = itineraryRepository.save(new Itinerary(trip, 1, start));
        TripPlace place = tripPlaceRepository.saveAndFlush(new TripPlace(day1, "광안리 숙소", "부산", "lodging",
                35.15, 129.11, null, "부산광역시 수영구", 1, PlaceSource.NORMAL, null));
        return new Setup(owner, editor, outsider, trip, place);
    }

    private void cleanUp(Setup s) {
        if (tripRepository.existsById(s.trip().getId())) {
            tripService.deleteTrip(s.owner(), s.trip().getId());
        }
        userRepository.deleteAll(List.of(s.owner(), s.editor(), s.outsider()));
    }

    @Test
    void 멤버가_아니면_403에_TRIP_MEMBER_REQUIRED_code를_받는다() throws Exception {
        Setup s = setup("cx1");
        RequestPostProcessor outsider = loginAs("cx1-outsider");
        String base = "/api/trips/" + s.trip().getId();

        mockMvc.perform(get(base).with(outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"))
                .andExpect(jsonPath("$.message").value("이 여행의 멤버가 아니에요."));
        mockMvc.perform(get(base + "/members").with(outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
        mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details").with(outsider)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"booked\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
        // 주인 전용 작업도 멤버가 아니면 멤버가 아니라는 code다(앱이 "이 여행에서 빠졌어요"로 안내).
        mockMvc.perform(delete(base).with(outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
        mockMvc.perform(post(base + "/share-link/rotate").with(outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
    }

    @Test
    void 편집자가_주인_전용_작업을_하면_403에_TRIP_OWNER_REQUIRED_code를_받는다() throws Exception {
        Setup s = setup("cx2");
        RequestPostProcessor editor = loginAs("cx2-editor");
        String base = "/api/trips/" + s.trip().getId();

        mockMvc.perform(delete(base).with(editor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_OWNER_REQUIRED"))
                .andExpect(jsonPath("$.message").value("여행을 만든 사람만 할 수 있어요."));
        mockMvc.perform(post(base + "/share-link/rotate").with(editor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_OWNER_REQUIRED"));
        mockMvc.perform(post(base + "/share-link").with(editor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_OWNER_REQUIRED"));
        mockMvc.perform(delete(base + "/members/" + s.owner().getId()).with(editor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_OWNER_REQUIRED"));
        assertThat(tripRepository.existsById(s.trip().getId())).isTrue();
    }

    @Test
    void 주인이_자기를_멤버에서_빼려고_하면_403에_TRIP_OWNER_CANNOT_LEAVE_code를_받는다() throws Exception {
        Setup s = setup("cx3");

        mockMvc.perform(delete("/api/trips/" + s.trip().getId() + "/members/" + s.owner().getId())
                        .with(loginAs("cx3-owner")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_OWNER_CANNOT_LEAVE"))
                .andExpect(jsonPath("$.message").value("여행을 만든 사람은 나갈 수 없어요."));
    }

    @Test
    void 남의_예약_표시를_풀면_예전처럼_BOOKING_UNMARK_FORBIDDEN이다() throws Exception {
        Setup s = setup("cx4");
        s.place().markBooked(s.owner().getId(), java.time.LocalDateTime.of(2026, 12, 21, 10, 0));
        tripPlaceRepository.saveAndFlush(s.place());

        mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details").with(loginAs("cx4-editor"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"booked\":false}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BOOKING_UNMARK_FORBIDDEN"));
    }

    @Test
    void 없는_일차의_동선_복원은_409가_아니라_404다() throws Exception {
        Setup s = setup("cx5");

        mockMvc.perform(post("/api/trips/" + s.trip().getId() + "/days/9/restore").with(loginAs("cx5-editor"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"places\":[]}"))
                .andExpect(status().isNotFound());
        // 그날 장소 목록이 달라진 경우는 예전처럼 409다.
        mockMvc.perform(post("/api/trips/" + s.trip().getId() + "/days/1/restore").with(loginAs("cx5-editor"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"places\":[]}"))
                .andExpect(status().isConflict());
    }

    /**
     * 잠금 순서를 맞춘 뒤에도 DB가 교착을 알리면 그 요청은 되돌려진 것이므로 500이 아니라 409와 최신 여행이다(T103).
     * PostgreSQL 교착은 CannotAcquireLockException으로 올라온다.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 편집이_DB_교착으로_되돌려지면_500이_아니라_409다() throws Exception {
        Setup s = setup("cx9");
        try {
            doThrow(new CannotAcquireLockException("deadlock detected"))
                    .when(tripChanges).record(any(Trip.class), any(User.class), eq("PLACE_DETAILS"), anyString());

            mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details")
                            .with(loginAs("cx9-editor"))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"memo\":\"교착 메모\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"))
                    .andExpect(jsonPath("$.latest.id").value(s.trip().getId()));

            assertThat(tripPlaceRepository.findById(s.place().getId()).orElseThrow().getMemo()).isNull();
        } finally {
            cleanUp(s);
        }
    }

    /**
     * 버전을 확인하지 않는 경로(멤버 내보내기·나가기, 공유 링크)가 교착으로 되돌려지면 맞출 버전이 없다. 예전에는
     * latest 없는 VERSION_CONFLICT였다(T104). 다시 시도하라는 CONCURRENT_UPDATE와 문구로 답한다.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 버전과_무관한_멤버_내보내기와_공유_링크가_교착으로_되돌려지면_CONCURRENT_UPDATE다() throws Exception {
        Setup s = setup("cx10");
        try {
            doThrow(new CannotAcquireLockException("deadlock detected"))
                    .when(tripChanges).record(any(Trip.class), any(User.class), eq("MEMBER_REMOVED"), anyString());
            doThrow(new CannotAcquireLockException("deadlock detected"))
                    .when(tripChanges).record(any(Trip.class), any(User.class), eq("LINK_CREATED"), anyString());

            mockMvc.perform(delete("/api/trips/" + s.trip().getId() + "/members/" + s.editor().getId())
                            .with(loginAs("cx10-owner")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"))
                    .andExpect(jsonPath("$.message").value("다른 사람이 같은 여행을 바꾸는 중이었어요. 다시 시도해 주세요."))
                    .andExpect(jsonPath("$.latest").doesNotExist());
            mockMvc.perform(post("/api/trips/" + s.trip().getId() + "/share-link").with(loginAs("cx10-owner")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"))
                    .andExpect(jsonPath("$.latest").doesNotExist());

            assertThat(jdbc.queryForObject("select count(*) from trip_members where trip_id=? and user_id=?",
                    Integer.class, s.trip().getId(), s.editor().getId())).isOne();
        } finally {
            cleanUp(s);
        }
    }

    /**
     * 편집자가 여행을 읽은 뒤 주인이 여행을 지우고 커밋하면, 편집자의 변경 기록이 지워진 여행을 가리켜 500이었다.
     * 지워진 여행이면 404로 돌려준다(앱은 여행을 목록에서 뺀다).
     * 테스트 트랜잭션 없이 요청이 운영처럼 자기 트랜잭션에서 돈다. 요청이 장소와 여행을 읽고 변경 기록을 남기기 직전에
     * 다른 스레드가 여행을 지우고 커밋한다.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 여행을_읽은_뒤_주인이_지우면_편집_요청은_500이_아니라_404다() throws Exception {
        Setup s = setup("cx6");
        try {
            doAnswer(invocation -> {
                assertThat(CompletableFuture.supplyAsync(() -> tripService.deleteTrip(s.owner(), s.trip().getId()))
                        .get(10, TimeUnit.SECONDS)).isTrue();
                return invocation.callRealMethod();
            }).when(tripChanges).record(any(Trip.class), any(User.class), eq("PLACE_DETAILS"), anyString());

            mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details")
                            .with(loginAs("cx6-editor"))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"memo\":\"늦게 쓴 메모\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));

            assertThat(tripRepository.existsById(s.trip().getId())).isFalse();
            assertThat(tripPlaceRepository.existsById(s.place().getId())).isFalse();
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=?",
                    Integer.class, s.trip().getId())).isZero();
        } finally {
            cleanUp(s);
        }
    }

    /**
     * 참여가 여행 행을 잠근 채 멤버를 넣는 동안 주인이 여행을 지우면, 삭제가 그 새 멤버를 보지 못해 외래 키 오류가 날 수 있었다.
     * 삭제도 여행 행을 먼저 잠가 참여가 끝난 뒤의 멤버까지 함께 지운다.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 참여가_여행을_잠근_동안의_삭제는_참여가_끝난_뒤_새_멤버까지_지운다() throws Exception {
        Setup s = setup("cx7");
        User joiner = userRepository.save(new User("google", "cx7-joiner", "늦은 친구", null));
        try {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch deleteStarted = new CountDownLatch(1);
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<?> join = pool.submit(() -> tx.executeWithoutResult(status -> {
                    Trip trip = tripRepository.lockById(s.trip().getId()).orElseThrow();
                    locked.countDown();
                    try {
                        deleteStarted.await(5, TimeUnit.SECONDS);
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    trip.getMembers().add(new TripMember(joiner, TripMember.Role.EDITOR));
                }));
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Boolean> deletion = pool.submit(() -> {
                    deleteStarted.countDown();
                    return tripService.deleteTrip(s.owner(), s.trip().getId());
                });
                join.get(10, TimeUnit.SECONDS);
                assertThat(deletion.get(10, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(tripRepository.existsById(s.trip().getId())).isFalse();
            assertThat(jdbc.queryForObject("select count(*) from trip_members where trip_id=?",
                    Integer.class, s.trip().getId())).isZero();
        } finally {
            cleanUp(s);
            userRepository.delete(joiner);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void 두_사람이_같은_장소를_동시에_예약하면_한_명만_체크되고_기록과_알림은_하나다() throws Exception {
        Setup s = setup("cx8");
        User second = userRepository.save(new User("google", "cx8-second", "수아", null));
        try {
            Trip trip = tripRepository.findById(s.trip().getId()).orElseThrow();
            trip.getMembers().add(new TripMember(second, TripMember.Role.EDITOR));
            tripRepository.saveAndFlush(trip);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<Future<Integer>> results = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                for (String sub : List.of("cx8-editor", "cx8-second")) {
                    results.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return mockMvc.perform(patch("/api/trip-places/" + s.place().getId() + "/details")
                                        .with(loginAs(sub)).contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"booked\":true}"))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuses = new ArrayList<>();
                for (Future<Integer> result : results) {
                    statuses.add(result.get(10, TimeUnit.SECONDS));
                }
                // 늦은 쪽은 낙관적 잠금에 걸려 409이거나, 앞 요청이 커밋된 뒤 읽어 같은 상태라 바뀐 것 없는 200이다.
                assertThat(statuses).contains(200).allMatch(code -> code == 200 || code == 409);
            }
            TripPlace saved = tripPlaceRepository.findById(s.place().getId()).orElseThrow();
            assertThat(saved.getBookedByUserId()).isIn(s.editor().getId(), second.getId());
            assertThat(jdbc.queryForObject("select count(*) from trip_activity where trip_id=? and type='PLACE_BOOKED'",
                    Integer.class, s.trip().getId())).isOne();
        } finally {
            cleanUp(s);
            userRepository.delete(second);
        }
    }
}

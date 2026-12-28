package com.trova.backend.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripMember;
import com.trova.backend.entity.User;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import com.trova.backend.service.TripMembershipService;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.OAuth2LoginRequestPostProcessor;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:trip-events;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "app.web-app-url=https://pwa.example.test"})
@org.springframework.test.context.event.RecordApplicationEvents
// Mock response headers are not thread-safe: the SSE writer can update them during printing.
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class TripEventsHttpTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired TripRepository trips;
    @Autowired JwtService jwt;
    @Autowired org.springframework.security.oauth2.client.registration.ClientRegistrationRepository providers;
    @Autowired TripMembershipService memberships;
    @Autowired TripStreams streams;

    @Autowired org.springframework.test.context.event.ApplicationEvents events;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired com.trova.backend.service.TripChanges changes;

    @Test void publishesCommittedVersionAndDiscardsRolledBackChanges() {
        User owner = user();
        long id = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now())).getId();
        transactions.executeWithoutResult(tx -> {
            changes.record(trips.findById(id).orElseThrow(), owner, "TRIP_TITLE", "제목 변경");
            tx.setRollbackOnly();
        });
        assertThat(events.stream(TripChangedEvent.class)).isEmpty();
        transactions.executeWithoutResult(tx ->
                changes.record(trips.findById(id).orElseThrow(), owner, "TRIP_TITLE", "제목 변경"));
        assertThat(events.stream(TripChangedEvent.class)).containsExactly(new TripChangedEvent(id,
                trips.findById(id).orElseThrow().getVersion(), owner.getId(), owner.getNickname(), "TRIP_TITLE", "제목 변경"));
    }

    @Autowired com.trova.backend.service.TripService tripService;

    @Test void rolledBackDeletionKeepsTripAndPublishesNothing() {
        User owner = user();
        long id = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now())).getId();
        transactions.executeWithoutResult(tx -> {
            assertThat(tripService.deleteTrip(owner, id)).isTrue();
            tx.setRollbackOnly();
        });
        assertThat(trips.existsById(id)).isTrue();
        assertThat(events.stream(TripChangedEvent.class)).isEmpty();
    }

    User user() { return users.save(new User("google", UUID.randomUUID().toString(), "친구", null)); }

    @Test void pwaCanReadVersionAndRetryDelay() throws Exception {
        MockHttpServletResponse response = mvc.perform(get("/api/trips").header("Origin", "https://pwa.example.test")
                        .header("Authorization", "Bearer " + jwt.issue(user())))
                .andExpect(header().string("Access-Control-Allow-Origin", "https://pwa.example.test"))
                .andReturn().getResponse();
        assertThat(response.getHeader("Access-Control-Expose-Headers").split(", *"))
                .contains("X-Trip-Version", "Retry-After");
    }

    @Test void 같은_사용자의_네번째_실시간_연결도_200이다() throws Exception {
        User owner = user();
        Trip trip = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now()));
        String path = "/api/trips/" + trip.getId() + "/events";
        String bearer = "Bearer " + jwt.issue(owner);
        java.util.List<org.springframework.test.web.servlet.MvcResult> opened = new java.util.ArrayList<>();
        try {
            for (int count = 0; count < 4; count++) {
                opened.add(mvc.perform(get(path).header("Authorization", bearer))
                        .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn());
            }
            assertThat(opened.getFirst().getAsyncResult(3000)).isNull();
            assertThat(opened.getFirst().getResponse().getContentAsString())
                    .contains("event:replaced", "\"reason\":\"connection_limit\"");
            assertThat(streams.viewing(trip.getId(), owner.getId())).isTrue();
        } finally {
            for (org.springframework.test.web.servlet.MvcResult result : opened) {
                ((TripStream) result.getRequest().getAttribute(TripSseMvc.STREAM)).close();
            }
        }
    }

    @Test void nativeAndTicketStreamsRequireCurrentMembership() throws Exception {
        User owner = user();
        User editor = user();
        User outsider = user();
        Trip trip = new Trip(owner, "여행", LocalDate.now(), LocalDate.now());
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        trips.saveAndFlush(trip);
        String path = "/api/trips/" + trip.getId() + "/events";
        String token = "Bearer " + jwt.issue(editor);
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization", "Bearer " + jwt.issue(outsider))).andExpect(status().isForbidden());
        MvcResult nativeStream = mvc.perform(get(path).header("Authorization", token))
                .andExpect(request().asyncStarted()).andReturn();
        org.awaitility.Awaitility.await().untilAsserted(() ->
                assertThat(nativeStream.getResponse().getContentAsString()).contains("event:ready", "version"));
        String first = ticket(path, token);
        mvc.perform(get("/api/trips").param("ticket", first)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/trips").header("Authorization", "Bearer invalid")).andExpect(status().isUnauthorized());
        mvc.perform(get(path).param("ticket", first)).andExpect(request().asyncStarted());
        mvc.perform(get(path).param("ticket", first)).andExpect(status().isUnauthorized());
        String outstanding = ticket(path, token);
        memberships.remove(trip.getId(), editor.getId(), owner);
        assertThat(streams.viewing(trip.getId(), editor.getId())).isFalse();
        mvc.perform(get(path).param("ticket", outstanding)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/ticket").header("Authorization", token)).andExpect(status().isForbidden());
    }

    @Test void 멤버가_아니면_표_발급과_스트림_거절에_TRIP_MEMBER_REQUIRED_code가_실린다() throws Exception {
        User owner = user();
        User outsider = user();
        Trip trip = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now()));
        String path = "/api/trips/" + trip.getId() + "/events";
        String bearer = "Bearer " + jwt.issue(outsider);

        mvc.perform(post(path + "/ticket").header("Authorization", bearer))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"))
                .andExpect(jsonPath("$.message").value("이 여행의 멤버가 아니에요."));
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "text/event-stream, application/json"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "*/*"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TRIP_MEMBER_REQUIRED"));
        // EventSource처럼 text/event-stream만 받는 요청에는 JSON 본문을 쓸 수 없어 상태만 403이다.
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "text/event-stream"))
                .andExpect(status().isForbidden());
    }

    @Test void 지워진_여행의_표_발급과_스트림은_404다() throws Exception {
        User owner = user();
        User outsider = user();
        long id = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now())).getId();
        String path = "/api/trips/" + id + "/events";
        String bearer = "Bearer " + jwt.issue(owner);
        String outstanding = ticket(path, bearer);
        tripService.deleteTrip(owner, id);

        mvc.perform(post(path + "/ticket").header("Authorization", bearer)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "text/event-stream, application/json"))
                .andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "*/*"))
                .andExpect(status().isNotFound());
        // EventSource처럼 text/event-stream만 받는 요청도 본문 없이 상태 404를 받는다.
        MvcResult eventSource = mvc.perform(get(path).header("Authorization", bearer).header("Accept", "text/event-stream"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(eventSource.getRequest().isAsyncStarted()).isFalse();
        // 지우기 전에 받은 표로 열어도 404다.
        mvc.perform(get(path).param("ticket", outstanding).header("Accept", "text/event-stream"))
                .andExpect(status().isNotFound());
        // 다른 여행 API와 같은 순서: 여행이 없으면 멤버 여부보다 404가 먼저다.
        String stranger = "Bearer " + jwt.issue(outsider);
        mvc.perform(post(path + "/ticket").header("Authorization", stranger)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", stranger).header("Accept", "text/event-stream"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/trips/" + id).header("Authorization", stranger)).andExpect(status().isNotFound());
    }

    @Test void 열린_스트림은_여행을_지우면_삭제_이벤트로_끝나고_다시_연결은_404다() throws Exception {
        User owner = user();
        User editor = user();
        Trip trip = new Trip(owner, "여행", LocalDate.now(), LocalDate.now());
        trip.getMembers().add(new TripMember(editor, TripMember.Role.EDITOR));
        long id = trips.saveAndFlush(trip).getId();
        String path = "/api/trips/" + id + "/events";
        String bearer = "Bearer " + jwt.issue(editor);
        MvcResult open = mvc.perform(get(path).header("Authorization", bearer))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
        org.awaitility.Awaitility.await().untilAsserted(() ->
                assertThat(open.getResponse().getContentAsString()).contains("event:ready"));

        tripService.deleteTrip(owner, id);

        assertThat(open.getAsyncResult(3000)).isNull();
        String body = open.getResponse().getContentAsString();
        assertThat(body).contains("event:changed", "\"type\":\"TRIP_DELETED\"");
        assertThat(body.trim()).endsWith("}");
        assertThat(streams.viewing(id, editor.getId())).isFalse();
        // 앱이 끊긴 스트림을 다시 열려고 하면 표 발급도 스트림도 404다.
        mvc.perform(post(path + "/ticket").header("Authorization", bearer)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", bearer).header("Accept", "text/event-stream"))
                .andExpect(status().isNotFound());
    }

    @Test void logoutRevokesSessionTicketAndStream() throws Exception {
        User owner = user();
        Trip trip = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now()));
        String path = "/api/trips/" + trip.getId() + "/events";
        MockHttpSession session = new org.springframework.mock.web.MockHttpSession();
        session.setMaxInactiveInterval(1800);
        OAuth2LoginRequestPostProcessor login = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login()
                .clientRegistration(providers.findByRegistrationId("google")).attributes(a -> a.put("sub", owner.getProviderUserId()));
        String first = mvc.perform(post(path + "/ticket").session(session).with(login))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String spare = mvc.perform(post(path + "/ticket").session(session).with(login))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        MvcResult ticketStream = mvc.perform(get(path).param("ticket", new ObjectMapper().readTree(first).get("ticket").asText()))
                .andExpect(request().asyncStarted()).andReturn();
        MvcResult sessionStream = mvc.perform(get(path).session(session).with(login))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(post("/api/auth/logout").session(session)).andExpect(status().isOk());
        mvc.perform(get(path).param("ticket", new ObjectMapper().readTree(spare).get("ticket").asText()))
                .andExpect(status().isUnauthorized());
        streams.heartbeat();
        assertThat(ticketStream.getAsyncResult(3000)).isNull();
        assertThat(sessionStream.getAsyncResult(3000)).isNull();
        assertThat(streams.viewing(trip.getId(), owner.getId())).isFalse();
    }

    @Test void accountSuspensionInvalidatesOutstandingTicket() throws Exception {
        User owner = user();
        Trip trip = trips.saveAndFlush(new Trip(owner, "여행", LocalDate.now(), LocalDate.now()));
        String path = "/api/trips/" + trip.getId() + "/events";
        String outstanding = ticket(path, "Bearer " + jwt.issue(owner));
        owner.suspend();
        users.saveAndFlush(owner);
        mvc.perform(get(path).param("ticket", outstanding)).andExpect(status().isForbidden());
    }

    private String ticket(String path, String bearer) throws Exception {
        String body = mvc.perform(post(path + "/ticket").header("Authorization", bearer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(body).get("ticket").asText();
    }
}

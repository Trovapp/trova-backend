package com.trova.backend.config;

import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import com.trova.backend.repository.TripRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.ObservationFilterChainDecorator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Security 관찰을 감싸기까지 뺐는지(#739), 그래도 인증·인가 응답은 그대로인지 본다.
 * 관찰 레지스트리는 살아 있고(HTTP 요청 지표는 그대로 남음) 보안 필터 체인만 관찰로 감싸지 않는다.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityObservationOffTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObservationRegistry observationRegistry;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired @Qualifier("springSecurityFilterChain") private jakarta.servlet.Filter springSecurityFilterChain;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository users;
    @Autowired private TripRepository trips;

    @Test
    void 관찰_레지스트리는_켜져_있지만_보안_필터_체인은_관찰로_감싸지_않는다() {
        assertThat(observationRegistry.isNoop()).as("관찰이 꺼진 레지스트리면 이 시험이 아무것도 가르지 못한다").isFalse();
        // 빈은 WebSecurityConfiguration이 한 겹 더 싼 것이라 안쪽의 실제 체인 프록시를 꺼내 본다.
        Object inner = ReflectionTestUtils.getField(springSecurityFilterChain, "springSecurityFilterChain");
        FilterChainProxy proxy = (FilterChainProxy) (inner != null ? inner : springSecurityFilterChain);
        Object decorator = ReflectionTestUtils.getField(proxy, "filterChainDecorator");
        assertThat(decorator).isNotInstanceOf(ObservationFilterChainDecorator.class);
    }

    @Test
    void 로그인하지_않으면_401_남의_여행이면_403이고_보안_관찰_지표는_없다() throws Exception {
        String key = UUID.randomUUID().toString().substring(0, 8);
        User owner = users.save(new User("google", "sec-obs-owner-" + key, "주인", null));
        User stranger = users.save(new User("google", "sec-obs-stranger-" + key, "남", null));
        Trip trip = trips.save(new Trip(owner, "남의 여행", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 2)));

        mockMvc.perform(get("/api/trips")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/trips").header("Authorization", "Bearer not-a-token")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/trips/" + trip.getId()).header("Authorization", "Bearer " + jwtService.issue(stranger)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/actions").header("Authorization", "Bearer " + jwtService.issue(stranger)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/trips/" + trip.getId()).header("Authorization", "Bearer " + jwtService.issue(owner)))
                .andExpect(status().isOk());

        assertThat(meterRegistry.getMeters()).extracting(Meter::getId).extracting(Meter.Id::getName)
                .noneMatch(name -> name.startsWith("spring.security"));
    }
}

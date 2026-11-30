package com.trova.backend.controller;

import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.entity.User;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.UserRepository;
import com.trova.backend.security.JwtService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 장소 목록(GET /api/places)의 DB 문장 수가 장소 개수에 따라 늘지 않아야 한다.
 * 장소마다 다시 읽으면(N+1) 원격 DB 왕복이 장소 수만큼 쌓여 목록이 수 초로 느려진다(#580).
 * 운영처럼 요청마다 트랜잭션이 없는 상태를 보려고 테스트 트랜잭션을 쓰지 않는다(데이터는 커밋된다).
 * 목록 캐시(ADR 0062)를 피하려고 사용자마다 처음 한 번만 부른다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class PlaceListQueryCountTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private UserRepository userRepository;
    @Autowired private ProcessingJobRepository processingJobRepository;
    @Autowired private SavedPlaceRepository savedPlaceRepository;

    @Test
    void 장소가_많아도_목록_조회_DB_문장_수는_장소_하나일_때와_같다() throws Exception {
        long one = statementsForListOf("query-count-one", 1);
        long many = statementsForListOf("query-count-many", 30);

        System.out.println("[#580] /api/places 문장 수: 장소 1개=" + one + ", 장소 30개=" + many);
        assertThat(many).isEqualTo(one);
    }

    private long statementsForListOf(String providerUserId, int placeCount) throws Exception {
        User user = userRepository.save(new User("google", providerUserId, "목록", null));
        ProcessingJob job = new ProcessingJob(user, "https://youtu.be/" + providerUserId, SourcePlatform.YOUTUBE);
        job.markDone();
        processingJobRepository.save(job);
        for (int i = 0; i < placeCount; i++) {
            SavedPlace place = new SavedPlace(job, user, "장소" + i, "제주", "cafe", 33.4, 126.5);
            place.applyVideoNotes(List.of("메모 " + i));
            savedPlaceRepository.save(place);
        }
        String bearer = "Bearer " + jwtService.issue(user);

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        mockMvc.perform(get("/api/places").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(placeCount))
                .andExpect(jsonPath("$[0].videoNotes[0]").exists());
        return stats.getPrepareStatementCount();
    }
}

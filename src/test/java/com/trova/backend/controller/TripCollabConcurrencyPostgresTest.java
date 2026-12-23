package com.trova.backend.controller;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 같은 동시성 시나리오를 운영과 같은 PostgreSQL 17에서 다시 돌린다(T103). 행 잠금을 기다리는 방식과 교착 처리가 H2와 달라서다.
 * Docker가 없는 환경(CI 등)에서는 건너뛴다.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {"app.share-link.public-per-minute=100000", "spring.jpa.hibernate.ddl-auto=create"})
// 컨테이너가 이 클래스와 함께 내려가므로 컨텍스트도 캐시에 남기지 않는다(PersonalizationPgvectorEquivalenceTest와 같은 이유).
@DirtiesContext
// 스프링은 부모 클래스의 중첩 @TestConfiguration을 찾지 않으므로 H2 판의 시험 설정(EventLog)을 직접 가져온다.
@Import(TripCollabConcurrencyTest.Events.class)
class TripCollabConcurrencyPostgresTest extends TripCollabConcurrencyTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.1-pg17").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }
}

package com.trova.backend.controller;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** DB 연결 풀 대기 시간 초과는 500 대신 바로 503 + Retry-After(#594). 다른 DB 오류는 그대로 둔다. */
class DbPoolBusyHandlerTest {

    private static final String HIKARI_TIMEOUT =
            "HikariPool-1 - Connection is not available, request timed out after 3001ms (total=10, active=10, idle=0, waiting=40)";

    private SimpleMeterRegistry registry;
    private MockMvc mvc;

    @RestController
    static class Throwing {

        @GetMapping("/tx")
        String tx() {
            // @Transactional 시작에서 연결을 못 얻은 경우(복제 로그에서 가장 많았다)
            throw new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                    new RuntimeException("Unable to acquire JDBC Connection", new SQLTransientConnectionException(HIKARI_TIMEOUT)));
        }

        @GetMapping("/repo")
        String repo() {
            // 트랜잭션 밖 저장소 호출(Hibernate JDBCConnectionException 변환)
            throw new DataAccessResourceFailureException("Unable to acquire JDBC Connection",
                    new SQLTransientConnectionException(HIKARI_TIMEOUT));
        }

        @GetMapping("/jdbc")
        String jdbc() {
            throw new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection", new SQLTransientConnectionException(HIKARI_TIMEOUT));
        }

        @GetMapping("/down")
        String down() {
            throw new DataAccessResourceFailureException("DB down", new SQLException("Connection refused"));
        }
    }

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        mvc = MockMvcBuilders.standaloneSetup(new Throwing())
                .setControllerAdvice(new DbPoolBusyHandler(7, registry))
                .build();
    }

    @Test
    void 트랜잭션_시작에서_연결_대기가_넘치면_503과_Retry_After를_준다() throws Exception {
        mvc.perform(get("/tx"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "7"))
                .andExpect(jsonPath("$.code").value("DB_BUSY"));
        assertThat(registry.get("trova.db.pool.busy").counter().count()).isEqualTo(1.0);
    }

    @Test
    void 트랜잭션_밖_저장소_호출에서_연결_대기가_넘쳐도_503이다() throws Exception {
        mvc.perform(get("/repo"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "7"));
    }

    @Test
    void JDBC_연결_얻기_실패도_풀_대기_초과면_503이다() throws Exception {
        mvc.perform(get("/jdbc"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "7"));
    }

    @Test
    void 풀_대기_초과가_아닌_DB_오류는_503으로_바꾸지_않는다() {
        assertThatThrownBy(() -> mvc.perform(get("/down")))
                .hasRootCauseInstanceOf(SQLException.class)
                .hasRootCauseMessage("Connection refused");
        assertThat(registry.find("trova.db.pool.busy").counter()).satisfiesAnyOf(
                counter -> assertThat(counter).isNull(),
                counter -> assertThat(counter.count()).isZero());
    }
}

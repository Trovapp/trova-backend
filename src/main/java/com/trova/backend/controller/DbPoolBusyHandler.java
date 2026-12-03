package com.trova.backend.controller;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.sql.SQLTransientConnectionException;
import java.util.Map;

/**
 * DB 연결 풀(Hikari)에서 연결을 기다리다 시간이 다 되면 500 대신 바로 503 + Retry-After(#594, docs/memory-diet/02-pools).
 * 3단계 복제 50명에서 응답 없음의 대부분이 연결 대기 30초 초과였다. 대기 시간은 application.yml(spring.datasource.hikari.connection-timeout)에서
 * 짧게 두고, 여기서는 그 초과만 503으로 바꾼다. DB가 내려간 것 같은 다른 연결 오류는 바꾸지 않는다(원래대로 500).
 * 연결을 기다린 자리에 따라 감싸는 예외가 셋이다: 트랜잭션 시작(CannotCreateTransactionException), 트랜잭션 밖 저장소 호출
 * (DataAccessResourceFailureException), JdbcTemplate(CannotGetJdbcConnectionException — 앞의 것의 하위 클래스).
 */
@RestControllerAdvice
public class DbPoolBusyHandler {

    private final int retryAfterSeconds;
    private final Counter busy;

    public DbPoolBusyHandler(@Value("${app.db-pool.busy-retry-after-seconds:5}") int retryAfterSeconds, MeterRegistry registry) {
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.busy = Counter.builder("trova.db.pool.busy")
                .description("DB 연결 대기 시간 초과로 503을 준 요청 수")
                .register(registry);
    }

    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<Map<String, String>> handle(RuntimeException e) {
        if (!isPoolTimeout(e)) {
            throw e;
        }
        busy.increment();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .body(Map.of("code", "DB_BUSY", "message", "지금 요청이 많아요. 잠시 후 다시 시도해 주세요."));
    }

    /** Hikari는 연결 대기 시간 초과를 SQLTransientConnectionException으로 알린다(DB 접속 실패는 다른 SQLException). */
    static boolean isPoolTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }
}

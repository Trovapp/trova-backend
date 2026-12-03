package com.trova.backend.controller;

import com.trova.backend.limits.HeavyWorkRejectedException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 무거운 경로의 동시 처리 상한에 닿으면 500·시간 초과 대신 바로 503 + Retry-After(#593, ADR 0066).
 * 앱의 apiFetch는 503을 ApiError로 바꾸고, 사진 조회는 그것을 빈 목록으로 처리한다(사진 칸 숨김).
 */
@RestControllerAdvice
public class HeavyWorkRejectedHandler {

    @ExceptionHandler(HeavyWorkRejectedException.class)
    public ResponseEntity<Map<String, String>> handle(HeavyWorkRejectedException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
                .body(Map.of("code", HeavyWorkRejectedException.CODE, "message", "지금 요청이 많아요. 잠시 후 다시 시도해 주세요."));
    }
}

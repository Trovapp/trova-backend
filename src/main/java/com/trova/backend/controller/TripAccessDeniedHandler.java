package com.trova.backend.controller;

import com.trova.backend.service.TripAccess;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 여행 권한 거절은 403과 이유 code(TRIP_MEMBER_REQUIRED, TRIP_OWNER_REQUIRED, TRIP_OWNER_CANNOT_LEAVE).
 * 문구(message)는 ApiErrorAdvice가 code로 채운다. 예전 앱은 상태 403만 보므로 그대로 동작한다.
 */
@RestControllerAdvice
public class TripAccessDeniedHandler {

    @ExceptionHandler(TripAccess.Denied.class)
    public ResponseEntity<Map<String, String>> handle(TripAccess.Denied e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", e.code()));
    }
}

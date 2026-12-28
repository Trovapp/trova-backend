package com.trova.backend.controller;

import com.trova.backend.service.TripService.BookingUnmarkForbiddenException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 남이 한 예약 표시를 풀려고 하면 403(정책 P6, 체크한 사람과 여행 주인만 풀 수 있다).
 * 앱은 code로 알아보고 message를 그대로 띄운다.
 */
@RestControllerAdvice
public class BookingUnmarkForbiddenHandler {

    public static final String CODE = "BOOKING_UNMARK_FORBIDDEN";

    public record BookingUnmarkForbiddenResponse(String code, String message) {
    }

    @ExceptionHandler(BookingUnmarkForbiddenException.class)
    public ResponseEntity<BookingUnmarkForbiddenResponse> handle(BookingUnmarkForbiddenException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new BookingUnmarkForbiddenResponse(CODE, e.getMessage()));
    }
}

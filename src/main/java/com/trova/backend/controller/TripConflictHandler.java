package com.trova.backend.controller;

import com.trova.backend.service.TripAccess;
import com.trova.backend.service.TripChanges;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice(assignableTypes = {TripController.class, TripMemberController.class, TripShareLinkController.class})
public class TripConflictHandler {
    private final TripController trips;
    private final JdbcTemplate jdbc;

    public TripConflictHandler(TripController trips, JdbcTemplate jdbc) {
        this.trips = trips;
        this.jdbc = jdbc;
    }

    public record Conflict(String code, TripController.TripDetailResponse latest) {}

    // 잠금 순서를 맞춰도 DB가 교착을 알리면(PessimisticLockingFailureException) 한쪽만 되돌려진 것이므로 500 대신
    // 버전 충돌과 같은 409와 최신 여행으로 답한다. 여행이 지워졌으면 최신 조회가 404를 돌려준다.
    @ExceptionHandler({TripChanges.VersionConflict.class, OptimisticLockingFailureException.class,
            PessimisticLockingFailureException.class})
    public ResponseEntity<?> conflict(HttpServletRequest request, Authentication authentication) {
        Long id = (Long) request.getAttribute(TripChanges.CONFLICT_TRIP);
        if (id == null) return ResponseEntity.status(409).body(new Conflict("VERSION_CONFLICT", null));
        ResponseEntity<TripController.TripDetailResponse> latest;
        try {
            latest = trips.getTrip(authentication, id);
        } catch (TripAccess.Denied denied) {
            // 충돌을 읽는 사이에 내보내졌다.
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", denied.code()));
        }
        if (!latest.getStatusCode().is2xxSuccessful()) return latest;
        return ResponseEntity.status(409).body(new Conflict("VERSION_CONFLICT", latest.getBody()));
    }

    /**
     * 편집 요청이 여행을 읽은 뒤 주인이 여행을 지우고 커밋하면, 변경 기록·장소 저장이 지워진 여행을 가리켜 외래 키 오류가 난다.
     * 여행이 정말 없어졌으면 다른 "없는 여행" 요청과 같은 404다. 여행이 남아 있으면 다른 원인이므로 그대로 500으로 둔다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> tripGone(HttpServletRequest request, DataIntegrityViolationException failure) {
        if (request.getAttribute(TripChanges.CONFLICT_TRIP) instanceof Long id && !tripExists(id)) {
            return ResponseEntity.notFound().build();
        }
        throw failure;
    }

    // JDBC로 센다. JPA 조회는 실패한 요청의 바뀐 여행을 먼저 내보내려다(auto flush) 다시 실패할 수 있다.
    private boolean tripExists(Long id) {
        Integer count = jdbc.queryForObject("select count(*) from trips where id=?", Integer.class, id);
        return count != null && count > 0;
    }
}

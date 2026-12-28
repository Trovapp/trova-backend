package com.trova.backend.service;

import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class TripAccess {
    /** 이 여행의 멤버가 아니다(내보내졌거나 나간 사람 포함). */
    public static final String MEMBER_REQUIRED = "TRIP_MEMBER_REQUIRED";
    /** 멤버이지만 여행을 만든 사람만 할 수 있는 작업이다. */
    public static final String OWNER_REQUIRED = "TRIP_OWNER_REQUIRED";
    /** 여행을 만든 사람은 멤버에서 빠질 수 없다. */
    public static final String OWNER_CANNOT_LEAVE = "TRIP_OWNER_CANNOT_LEAVE";

    private TripAccess() {}

    /**
     * 여행 권한 거절. 상태는 예전처럼 403이고 앱이 이유를 구분하도록 code를 싣는다(TripAccessDeniedHandler).
     * ResponseStatusException을 이어받아, 처리기가 JSON을 쓸 수 없는 응답(SSE 등)에서도 403으로 끝난다.
     */
    public static class Denied extends ResponseStatusException {
        private final String code;

        public Denied(String code) {
            super(HttpStatus.FORBIDDEN, code);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public static boolean requireMember(Trip trip, User user) {
        return requireMember(trip, user.getId());
    }

    /** 사용자 ID만으로 확인한다(ADR 0036) — requireMember(Trip, User)와 같은 규칙. */
    public static boolean requireMember(Trip trip, Long userId) {
        if (isMember(trip, userId)) {
            return true;
        }
        throw new Denied(MEMBER_REQUIRED);
    }

    /** 멤버가 아니면 MEMBER_REQUIRED, 멤버이지만 주인이 아니면 OWNER_REQUIRED. */
    public static boolean requireOwner(Trip trip, User user) {
        if (trip.getUser().getId().equals(user.getId())) return true;
        throw new Denied(isMember(trip, user.getId()) ? OWNER_REQUIRED : MEMBER_REQUIRED);
    }

    private static boolean isMember(Trip trip, Long userId) {
        return trip.getUser().getId().equals(userId) || trip.getMembers().stream()
                .anyMatch(member -> member.getUser().getId().equals(userId));
    }
}

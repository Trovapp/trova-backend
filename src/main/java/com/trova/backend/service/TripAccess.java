package com.trova.backend.service;

import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class TripAccess {
    private TripAccess() {}

    public static boolean requireMember(Trip trip, User user) {
        return requireMember(trip, user.getId());
    }

    /** 사용자 ID만으로 확인한다(ADR 0036) — requireMember(Trip, User)와 같은 규칙. */
    public static boolean requireMember(Trip trip, Long userId) {
        if (trip.getUser().getId().equals(userId) || trip.getMembers().stream()
                .anyMatch(member -> member.getUser().getId().equals(userId))) {
            return true;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    public static boolean requireOwner(Trip trip, User user) {
        if (trip.getUser().getId().equals(user.getId())) return true;
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
}

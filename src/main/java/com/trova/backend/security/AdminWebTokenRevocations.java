package com.trova.backend.security;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 관리자 웹 토큰(aud=admin-web) 즉시 폐기(#605, ADR 0068). 관리자별로 "이 시각까지 발급된 관리자 웹 토큰은 거부"를 둔다.
 * 운영 서버가 1대라 메모리로 충분하다. 서버가 다시 뜨면 사라지지만 관리자 웹 토큰은 1시간짜리라 받아들인다(ADR 0068).
 * JWT의 iat는 초 단위로 잘리므로 로그아웃한 그 초에 발급된 토큰도 거부한다 — 로그아웃 전 토큰이 남지 않게.
 */
@Component
public class AdminWebTokenRevocations {

    private final Map<Long, Instant> revokedThrough = new ConcurrentHashMap<>();

    /** 그 관리자가 지금까지 받은 관리자 웹 토큰을 모두 끊는다. 더 이른 시각으로는 되돌리지 않는다. */
    public void revokeAll(Long userId, Instant now) {
        Instant second = now.truncatedTo(ChronoUnit.SECONDS);
        revokedThrough.merge(userId, second, (current, next) -> next.isAfter(current) ? next : current);
    }

    /** 끊긴 토큰이면 true. 로그아웃한 관리자의 iat 없는 토큰은 언제 발급됐는지 알 수 없어 거부한다. */
    public boolean isRevoked(Long userId, Instant issuedAt) {
        Instant through = revokedThrough.get(userId);
        if (through == null) {
            return false;
        }
        return issuedAt == null || !issuedAt.isAfter(through);
    }
}

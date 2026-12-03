package com.trova.backend.security;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 관리자 웹 토큰 즉시 폐기(#605) — 관리자별 "이 시각까지 발급된 토큰은 거부". JWT의 iat는 초 단위라 같은 초도 거부한다. */
class AdminWebTokenRevocationsTest {

    private final AdminWebTokenRevocations revocations = new AdminWebTokenRevocations();

    @Test
    void 로그아웃하지_않은_관리자의_토큰은_거부하지_않는다() {
        assertThat(revocations.isRevoked(1L, Instant.parse("2026-12-03T10:00:00Z"))).isFalse();
        // 예전 토큰은 iat가 없을 수 있다 — 로그아웃 전이면 지금처럼 받는다.
        assertThat(revocations.isRevoked(1L, null)).isFalse();
    }

    @Test
    void 로그아웃_시각까지_발급된_토큰은_거부하고_그_뒤_초에_발급된_토큰은_받는다() {
        revocations.revokeAll(1L, Instant.parse("2026-12-03T10:00:00.700Z"));

        assertThat(revocations.isRevoked(1L, Instant.parse("2026-12-03T09:59:59Z"))).isTrue();
        // iat는 초 단위로 잘리므로 로그아웃과 같은 초에 발급된 토큰은 로그아웃 전일 수 있다 — 거부한다.
        assertThat(revocations.isRevoked(1L, Instant.parse("2026-12-03T10:00:00Z"))).isTrue();
        assertThat(revocations.isRevoked(1L, Instant.parse("2026-12-03T10:00:01Z"))).isFalse();
    }

    @Test
    void 로그아웃한_관리자의_iat_없는_토큰은_거부한다() {
        revocations.revokeAll(1L, Instant.parse("2026-12-03T10:00:00Z"));

        assertThat(revocations.isRevoked(1L, null)).isTrue();
    }

    @Test
    void 한_관리자의_로그아웃은_다른_관리자의_토큰에_영향이_없다() {
        revocations.revokeAll(1L, Instant.parse("2026-12-03T10:00:00Z"));

        assertThat(revocations.isRevoked(2L, Instant.parse("2026-12-03T09:00:00Z"))).isFalse();
    }

    @Test
    void 더_이른_시각으로_다시_로그아웃해도_기준이_뒤로_돌아가지_않는다() {
        revocations.revokeAll(1L, Instant.parse("2026-12-03T10:00:00Z"));
        revocations.revokeAll(1L, Instant.parse("2026-12-03T09:00:00Z"));

        assertThat(revocations.isRevoked(1L, Instant.parse("2026-12-03T09:30:00Z"))).isTrue();
    }
}

package com.trova.backend.admin.analytics;

/**
 * PostHog 조회 실패. kind: unauthorized(401·403) · network(닿지 못함·시간 초과) · upstream(그 밖).
 * code·detail은 서버 로그용이고 화면 응답에는 넣지 않는다. 메시지에 키·응답 본문을 넣지 않는다.
 */
class PostHogException extends RuntimeException {

    private final String kind;
    private final Integer status;
    private final String code;
    private final String detail;

    PostHogException(String kind, Integer status, String code, String detail) {
        super("network".equals(kind) ? "PostHog에 닿지 못했어요" : "PostHog 응답 " + status, null, false, false);
        this.kind = kind;
        this.status = status;
        this.code = code;
        this.detail = detail;
    }

    String kind() {
        return kind;
    }

    Integer status() {
        return status;
    }

    String code() {
        return code;
    }

    String detail() {
        return detail;
    }
}

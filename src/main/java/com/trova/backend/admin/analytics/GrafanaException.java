package com.trova.backend.admin.analytics;

/**
 * Grafana(Prometheus) 조회 실패. kind: unauthorized · network(시간 초과 포함) · upstream.
 * detail은 서버 로그용(토큰을 지운 errorType·error)이고 화면 응답에는 넣지 않는다.
 */
class GrafanaException extends RuntimeException {

    private final String kind;
    private final Integer status;
    private final String detail;

    GrafanaException(String kind, Integer status, String detail) {
        super("network".equals(kind) ? "Grafana에 닿지 못했어요" : "Grafana 응답 " + status, null, false, false);
        this.kind = kind;
        this.status = status;
        this.detail = detail;
    }

    String kind() {
        return kind;
    }

    Integer status() {
        return status;
    }

    String detail() {
        return detail;
    }
}

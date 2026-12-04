package com.trova.backend.admin.analytics;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** PostHog·Grafana 조회 HTTP. 테스트에서는 가짜로 바꿔 끼운다. body가 null이면 GET. */
public interface AnalyticsHttp {

    CompletableFuture<Result> send(String url, Map<String, String> headers, String body);

    record Result(int status, String body) {

        boolean ok() {
            return status >= 200 && status < 300;
        }
    }
}

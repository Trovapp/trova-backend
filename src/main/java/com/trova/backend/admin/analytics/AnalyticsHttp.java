package com.trova.backend.admin.analytics;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** PostHog·Grafana 조회 HTTP. 테스트에서는 가짜로 바꿔 끼운다. body가 null이면 GET. */
public interface AnalyticsHttp {

    /** 응답 본문 상한(ADR 0069 §3). 넘으면 {@link BodyTooLargeException}으로 실패하고 화면에는 upstream으로 보인다. */
    int MAX_BODY_BYTES = 4 * 1024 * 1024;

    CompletableFuture<Result> send(String url, Map<String, String> headers, String body);

    record Result(int status, String body) {

        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** 응답 본문이 {@link #MAX_BODY_BYTES}를 넘음 */
    final class BodyTooLargeException extends IOException {

        public BodyTooLargeException() {
            super("응답 본문이 상한을 넘음", null);
        }
    }

    /** CompletionException 등 감싼 예외를 벗긴 원인 */
    static Throwable unwrap(Throwable e) {
        Throwable t = e;
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /** 로그용 원인 이름: 예외 클래스 이름만(메시지에는 키·주소가 섞일 수 있어 넣지 않는다) */
    static String causeName(Throwable e) {
        return e == null ? null : unwrap(e).getClass().getSimpleName();
    }
}

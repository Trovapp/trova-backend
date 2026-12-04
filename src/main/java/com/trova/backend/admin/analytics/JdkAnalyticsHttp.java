package com.trova.backend.admin.analytics;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Java 기본 HttpClient(비동기). 시간 제한은 요청마다 AnalyticsKeys.timeout(기본 10초). */
@Component
public class JdkAnalyticsHttp implements AnalyticsHttp {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Duration timeout;

    public JdkAnalyticsHttp(AnalyticsKeys keys) {
        this.timeout = keys.timeout();
    }

    @Override
    public CompletableFuture<Result> send(String url, Map<String, String> headers, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
        headers.forEach(b::header);
        if (body == null) {
            b.GET();
        } else {
            b.POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(r -> new Result(r.statusCode(), r.body()));
    }
}

package com.trova.backend.admin.analytics;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;

/**
 * Java 기본 HttpClient(비동기). 시간 제한은 요청마다 AnalyticsKeys.timeout(기본 10초).
 * 응답 처리·콜백은 작은 고정 실행기(데몬 2개)에서 돌아 동시 조회가 많아도 스레드가 늘지 않는다(ADR 0069 §3).
 * 본문은 {@link AnalyticsHttp#MAX_BODY_BYTES}까지만 받는다.
 */
@Component
public class JdkAnalyticsHttp implements AnalyticsHttp {

    static final int THREADS = 2;

    private final ExecutorService executor = Executors.newFixedThreadPool(THREADS,
            Thread.ofPlatform().daemon().name("admin-analytics-http-", 0).factory());
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .executor(executor)
            .build();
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
        return client.sendAsync(b.build(), info -> new LimitedBody(MAX_BODY_BYTES))
                .thenApply(r -> new Result(r.statusCode(), r.body()));
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    /** 상한까지만 모으는 UTF-8 본문. 넘으면 {@link BodyTooLargeException}으로 끝내고 연결을 끊는다. */
    static final class LimitedBody implements HttpResponse.BodySubscriber<String> {

        private final int max;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        LimitedBody(int max) {
            this.max = max;
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer b : items) {
                if ((long) buf.size() + b.remaining() > max) {
                    result.completeExceptionally(new BodyTooLargeException());
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[b.remaining()];
                b.get(chunk);
                buf.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(buf.toString(StandardCharsets.UTF_8));
        }
    }
}

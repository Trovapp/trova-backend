package com.trova.backend.admin.analytics;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdkAnalyticsHttpTest {

    private static final class FakeSubscription implements Flow.Subscription {

        final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public void request(long n) {
        }

        @Override
        public void cancel() {
            cancelled.set(true);
        }
    }

    private static ByteBuffer bytes(String s) {
        return ByteBuffer.wrap(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void 상한_안이면_UTF8_문자열로_모은다() throws Exception {
        JdkAnalyticsHttp.LimitedBody body = new JdkAnalyticsHttp.LimitedBody(16);
        body.onSubscribe(new FakeSubscription());
        body.onNext(List.of(bytes("{\"a\":"), bytes("\"한\"}")));
        body.onComplete();
        assertThat(body.getBody().toCompletableFuture().get()).isEqualTo("{\"a\":\"한\"}");
    }

    @Test
    void 상한을_넘으면_BodyTooLarge로_끝내고_연결을_끊는다() {
        JdkAnalyticsHttp.LimitedBody body = new JdkAnalyticsHttp.LimitedBody(8);
        FakeSubscription sub = new FakeSubscription();
        body.onSubscribe(sub);
        body.onNext(List.of(bytes("12345")));
        body.onNext(List.of(bytes("6789")));
        body.onComplete();
        CompletableFuture<String> result = body.getBody().toCompletableFuture();
        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(AnalyticsHttp.BodyTooLargeException.class);
        assertThat(sub.cancelled).isTrue();
    }

    @Test
    void 상한은_4MiB() {
        assertThat(AnalyticsHttp.MAX_BODY_BYTES).isEqualTo(4 * 1024 * 1024);
    }
}

package com.trova.backend.admin.analytics;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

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
    void 상한은_1MiB() {
        assertThat(AnalyticsHttp.MAX_BODY_BYTES).isEqualTo(1024 * 1024);
    }

    @Test
    void 원인_사슬_어디에_감싸여도_본문_상한_초과를_찾는다() {
        Throwable wrapped = new CompletionException(new IOException("wrapped", new AnalyticsHttp.BodyTooLargeException()));
        assertThat(AnalyticsHttp.hasCause(wrapped, AnalyticsHttp.BodyTooLargeException.class)).isTrue();
        assertThat(AnalyticsHttp.hasCause(new IOException("x"), AnalyticsHttp.BodyTooLargeException.class)).isFalse();
    }

    @Test
    void 실제_HttpClient로_상한을_넘는_본문을_받으면_BodyTooLarge가_원인에_남는다() throws Exception {
        byte[] big = new byte[AnalyticsHttp.MAX_BODY_BYTES + 1];
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, big.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(big);
            } catch (IOException ignored) {
                // 받는 쪽이 상한에서 연결을 끊으면 쓰기가 실패한다
            }
        });
        server.start();
        JdkAnalyticsHttp http = new JdkAnalyticsHttp(new AnalyticsKeys("", "", "", "", "", "", "", 5000));
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            CompletableFuture<AnalyticsHttp.Result> f = http.send(url, Map.of(), null);
            Throwable failure = catchThrowable(() -> f.get(10, TimeUnit.SECONDS));
            assertThat(AnalyticsHttp.hasCause(failure, AnalyticsHttp.BodyTooLargeException.class)).isTrue();
        } finally {
            http.close();
            server.stop(0);
        }
    }
}

package com.trova.backend.shipandping;

import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Shutdown;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.support.DefaultLifecycleProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class GracefulShutdownTest {
    @Test void 수신을_멈춘_서버가_비동기_요청의_잔여_결과를_전송하고_응답까지_기다린다() throws Exception {
        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        LinkedBlockingQueue<JsonNode> rows = new LinkedBlockingQueue<>();
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch acknowledge = new CountDownLatch(1);
        collector.createContext("/ingest", exchange -> {
            try (exchange) {
                JsonMapper.builder().build().readTree(exchange.getRequestBody()).get("records").forEach(rows::add);
                received.countDown();
                try {
                    acknowledge.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(202, -1);
            }
        });
        collector.start();
        URI endpoint = URI.create("http://127.0.0.1:" + collector.getAddress().getPort() + "/ingest");
        try (Sender sender = new Sender(UUID.randomUUID().toString(), endpoint, "test", Duration.ofHours(1));
             AnnotationConfigServletWebServerApplicationContext context = new AnnotationConfigServletWebServerApplicationContext();
             HttpClient client = HttpClient.newHttpClient()) {
            ShipAndPingConfig config = new ShipAndPingConfig();
            FilterRegistrationBean<RequestFilter> filter = config.shipAndPingFilter(sender, Duration.ofSeconds(10));
            // The second servlet path exercises the Valve fallback when no request filter runs.
            filter.setUrlPatterns(List.of("/api/trips"));
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            factory.setShutdown(Shutdown.GRACEFUL);
            config.shipAndPingArrival(false, filter).customize(factory);
            DefaultLifecycleProcessor lifecycle = new DefaultLifecycleProcessor();
            lifecycle.setTimeoutPerShutdownPhase(350);
            context.getBeanFactory().registerSingleton("lifecycleProcessor", lifecycle);
            lifecycle.setBeanFactory(context.getBeanFactory());
            context.getBeanFactory().registerSingleton("webServerFactory", factory);
            context.getBeanFactory().registerSingleton("requestFilter", filter);
            context.getBeanFactory().registerSingleton("shipAndPingShutdown", config.shipAndPingShutdown(sender));
            LinkedBlockingQueue<AsyncContext> active = new LinkedBlockingQueue<>();
            HttpServlet servlet = new HttpServlet() {
                @Override protected void doGet(HttpServletRequest req, HttpServletResponse res) {
                    AsyncContext async = req.startAsync();
                    async.setTimeout(0);
                    active.add(async);
                }
            };
            context.getBeanFactory().registerSingleton("probe", new ServletRegistrationBean<>(servlet, "/api/*"));
            context.refresh();
            int port = context.getWebServer().getPort();
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/trips"))
                    .timeout(Duration.ofSeconds(8)).build();
            CompletableFuture<HttpResponse<Void>> first = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            AsyncContext earlier = active.poll(3, TimeUnit.SECONDS);
            assertThat(earlier).isNotNull();
            HttpRequest early = HttpRequest.newBuilder(request.uri().resolve("/api/early")).timeout(Duration.ofSeconds(8)).build();
            client.sendAsync(early, HttpResponse.BodyHandlers.discarding());
            assertThat(active.poll(3, TimeUnit.SECONDS)).isNotNull();
            assertThat(sender.requestLoad().get("in_flight")).isEqualTo(2L);
            earlier.complete();
            assertThat(first.get(3, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(sender.requestLoad().get("in_flight")).isEqualTo(1L));

            CompletableFuture<Void> closing = CompletableFuture.runAsync(context::close);
            try {
                assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
                assertThat(closing).isNotDone();
                assertThatThrownBy(() -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
                    }
                }).isInstanceOf(IOException.class);
            } finally {
                acknowledge.countDown();
                closing.get(6, TimeUnit.SECONDS);
            }
            assertThat(sender.requestLoad()).containsEntry("in_flight", 0L).containsEntry("oldest_in_flight_ms", 0L);
            assertThat(rows).hasSize(2);
            assertThat(rows.remove().get("status").asInt()).isEqualTo(200);
            JsonNode aborted = rows.remove();
            assertThat(aborted.get("error_kind").asString()).isEqualTo("aborted");
            assertThat(aborted.get("status").asInt()).isZero();
        } finally {
            acknowledge.countDown();
            collector.stop(0);
        }
    }
}

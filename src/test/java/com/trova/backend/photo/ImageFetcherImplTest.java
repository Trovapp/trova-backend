package com.trova.backend.photo;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ImageFetcherImplTest {

    private HttpServer server;
    private String base;
    private final AtomicInteger privateHits = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/image", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, 3);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(new byte[]{1, 2, 3});
            }
        });
        server.createContext("/slow", exchange -> {
            // 헤더는 바로 보내고 본문은 0.2초마다 1바이트씩 — 헤더 마감만으로는 끝나지 않는다.
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream body = exchange.getResponseBody()) {
                for (int i = 0; i < 100; i++) {
                    body.write(1);
                    body.flush();
                    Thread.sleep(200);
                }
            } catch (InterruptedException | IOException e) {
                // 클라이언트가 끊으면 끝
            }
        });
        server.createContext("/redirect-public", exchange -> {
            exchange.getResponseHeaders().add("Location", "/image");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-private", exchange -> {
            exchange.getResponseHeaders().add("Location", "/private/image");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/private", exchange -> {
            privateHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/html", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(new byte[]{'h', 'i'});
            }
        });
        server.createContext("/down", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    /** 테스트 서버(루프백)는 허용하고, 경로가 /private로 시작하면 내부 주소로 본다. */
    private ImageFetcherImpl fetcher(Duration total) {
        return new ImageFetcherImpl(total, false, uri -> !uri.getPath().startsWith("/private"));
    }

    @Test
    void 이미지면_바이트를_받는다() {
        ImageFetcher.Result result = fetcher(Duration.ofSeconds(3)).fetch(base + "/image");

        assertThat(result.status()).isEqualTo(ImageFetcher.Status.OK);
        assertThat(result.bytes()).containsExactly(1, 2, 3);
    }

    @Test
    void 본문을_천천히_보내면_전체_마감에서_끊고_일시_실패() {
        long start = System.nanoTime();

        ImageFetcher.Result result = fetcher(Duration.ofSeconds(1)).fetch(base + "/slow");

        assertThat(result.status()).isEqualTo(ImageFetcher.Status.FAILED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void 리다이렉트는_따라가되_내부_주소로_가면_연결하지_않고_거부한다() {
        assertThat(fetcher(Duration.ofSeconds(3)).fetch(base + "/redirect-public").status())
                .isEqualTo(ImageFetcher.Status.OK);

        assertThat(fetcher(Duration.ofSeconds(3)).fetch(base + "/redirect-private").status())
                .isEqualTo(ImageFetcher.Status.REJECTED);
        assertThat(privateHits).hasValue(0);
    }

    @Test
    void 이미지가_아니면_거부_5xx는_일시_실패() {
        assertThat(fetcher(Duration.ofSeconds(3)).fetch(base + "/html").status()).isEqualTo(ImageFetcher.Status.REJECTED);
        assertThat(fetcher(Duration.ofSeconds(3)).fetch(base + "/down").status()).isEqualTo(ImageFetcher.Status.FAILED);
    }

    @Test
    void 기본_설정은_https가_아니거나_내부_주소면_요청하지_않는다() {
        ImageFetcherImpl production = new ImageFetcherImpl();

        assertThat(production.fetch(base + "/image").status()).isEqualTo(ImageFetcher.Status.REJECTED);
        assertThat(production.fetch("https://127.0.0.1:" + server.getAddress().getPort() + "/image").status())
                .isEqualTo(ImageFetcher.Status.REJECTED);
        assertThat(production.fetch("https://169.254.169.254/latest/meta-data").status())
                .isEqualTo(ImageFetcher.Status.REJECTED);
    }

    @Test
    void 사설_루프백_링크로컬_주소는_공개_주소가_아니다() throws Exception {
        for (String host : new String[]{"127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1", "169.254.169.254",
                "0.0.0.0", "100.64.0.1", "::1", "fe80::1", "fd00::1"}) {
            assertThat(ImageFetcherImpl.isPublicAddress(InetAddress.getByName(host))).as(host).isFalse();
        }
        assertThat(ImageFetcherImpl.isPublicAddress(InetAddress.getByName("8.8.8.8"))).isTrue();
        assertThat(ImageFetcherImpl.isPublicAddress(InetAddress.getByName("2001:4860:4860::8888"))).isTrue();
        assertThat(ImageFetcherImpl.isPublicHost(URI.create("https://localhost/x"))).isFalse();
    }
}

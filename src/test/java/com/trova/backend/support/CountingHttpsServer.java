package com.trova.backend.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 새 TLS 연결 수를 세는 로컬 HTTPS 시험 서버(T85). 서버는 연결마다 SSLEngine을 하나 만들므로 그 수가 곧 TLS 핸드셰이크 수다.
 * 인증서는 src/test/resources/tls/local-test.p12(localhost 자체 서명, 테스트 전용)이고, {@link #clientSslContext()}가 그것만 믿는다.
 */
public final class CountingHttpsServer implements AutoCloseable {

    private static final char[] PASSWORD = "changeit".toCharArray();

    private final HttpsServer server;
    private final AtomicInteger newConnections = new AtomicInteger();
    private final List<Received> received = new CopyOnWriteArrayList<>();

    /** 받은 요청 하나(메서드·경로·확인할 헤더). */
    public record Received(String method, String path, String googApiKey, String authorization) {
    }

    public CountingHttpsServer(String responseJson) throws Exception {
        KeyStore keyStore = loadKeyStore();
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD);
        SSLContext real = SSLContext.getInstance("TLS");
        real.init(kmf.getKeyManagers(), null, null);

        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(counting(real, newConnections)));
        server.createContext("/", exchange -> respond(exchange, responseJson));
        server.start();
    }

    private void respond(HttpExchange exchange, String responseJson) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            in.readAllBytes();
        }
        received.add(new Received(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Goog-Api-Key"),
                exchange.getRequestHeaders().getFirst("Authorization")));
        byte[] body = responseJson.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    public String baseUrl() {
        return "https://localhost:" + server.getAddress().getPort();
    }

    /** 지금까지 서버가 받은 새 TLS 연결 수. */
    public int newConnections() {
        return newConnections.get();
    }

    public List<Received> received() {
        return received;
    }

    /** 시험 서버 인증서만 믿는 클라이언트 TLS 설정. */
    public static SSLContext clientSslContext() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(loadKeyStore());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private static KeyStore loadKeyStore() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = CountingHttpsServer.class.getResourceAsStream("/tls/local-test.p12")) {
            keyStore.load(in, PASSWORD);
        }
        return keyStore;
    }

    /** 서버가 연결마다 부르는 createSSLEngine의 수를 센다. 나머지는 실제 SSLContext에 넘긴다. */
    private static SSLContext counting(SSLContext real, AtomicInteger counter) {
        SSLContextSpi spi = new SSLContextSpi() {
            @Override
            protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom random) {
            }

            @Override
            protected SSLSocketFactory engineGetSocketFactory() {
                return real.getSocketFactory();
            }

            @Override
            protected SSLServerSocketFactory engineGetServerSocketFactory() {
                return real.getServerSocketFactory();
            }

            @Override
            protected SSLEngine engineCreateSSLEngine() {
                counter.incrementAndGet();
                return real.createSSLEngine();
            }

            @Override
            protected SSLEngine engineCreateSSLEngine(String host, int port) {
                counter.incrementAndGet();
                return real.createSSLEngine(host, port);
            }

            @Override
            protected SSLSessionContext engineGetServerSessionContext() {
                return real.getServerSessionContext();
            }

            @Override
            protected SSLSessionContext engineGetClientSessionContext() {
                return real.getClientSessionContext();
            }

            @Override
            protected SSLParameters engineGetDefaultSSLParameters() {
                return real.getDefaultSSLParameters();
            }

            @Override
            protected SSLParameters engineGetSupportedSSLParameters() {
                return real.getSupportedSSLParameters();
            }
        };
        return new SSLContext(spi, real.getProvider(), "TLS") {
        };
    }
}

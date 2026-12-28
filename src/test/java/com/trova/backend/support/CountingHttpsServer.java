package com.trova.backend.support;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

/**
 * 새 TLS 연결 수를 세는 로컬 HTTPS 시험 서버(T85). 받은 소켓 하나 = TLS 핸드셰이크 하나다.
 *
 * - 요청마다 메서드·경로·쿼리·헤더·본문을 남긴다(Content-Length·chunked 본문 모두 읽는다).
 * - 응답은 처리 함수가 정한다(상태·본문). 연결은 HTTP/1.1 keep-alive로 열어 둔다.
 * - idleTimeout이 0보다 크면 그만큼 쉰 연결을 서버가 닫는다 — 연결 유지 시간을 짧은 값으로 흉내 낸다.
 *   (JDK HttpClient의 유지 시간 jdk.httpclient.keepalive.timeout은 JVM 전체 static이라 테스트마다 줄일 수 없다.)
 *
 * 인증서는 src/test/resources/tls/local-test.p12(localhost 자체 서명, 테스트 전용)이고, {@link #clientSslContext()}가 그것만 믿는다.
 */
public final class CountingHttpsServer implements AutoCloseable {

    private static final char[] PASSWORD = "changeit".toCharArray();

    private final SSLServerSocket serverSocket;
    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "counting-https");
        thread.setDaemon(true);
        return thread;
    });
    private final Function<Received, Response> handler;
    private final int idleTimeoutMillis;
    private final AtomicInteger newConnections = new AtomicInteger();
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();

    /** 받은 요청 하나. 헤더 이름은 대소문자를 가리지 않는다. */
    public record Received(String method, String path, String query, Map<String, String> headers, String body) {

        public String header(String name) {
            return headers.get(name);
        }

        public String googApiKey() {
            return header("X-Goog-Api-Key");
        }

        public String authorization() {
            return header("Authorization");
        }
    }

    /** 돌려줄 응답. gzip이면 요청이 Accept-Encoding에 gzip을 담았을 때만 본문을 gzip으로 압축해 보낸다(실제 Google·카카오처럼). */
    public record Response(int status, String body, boolean gzip) {

        public Response(int status, String body) {
            this(status, body, false);
        }

        public static Response json(String body) {
            return new Response(200, body);
        }

        public static Response gzipJson(String body) {
            return new Response(200, body, true);
        }
    }

    /** 모든 요청에 200과 같은 JSON을 돌려주고 쉬는 연결을 닫지 않는다. */
    public CountingHttpsServer(String responseJson) throws Exception {
        this(received -> Response.json(responseJson), Duration.ZERO);
    }

    public CountingHttpsServer(Function<Received, Response> handler, Duration idleTimeout) throws Exception {
        this.handler = handler;
        this.idleTimeoutMillis = (int) idleTimeout.toMillis();
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(loadKeyStore(), PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        serverSocket = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress());
        workers.execute(this::acceptLoop);
    }

    public String baseUrl() {
        return "https://localhost:" + serverSocket.getLocalPort();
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
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // 닫는 중 오류는 무시한다.
        }
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        workers.shutdownNow();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                newConnections.incrementAndGet();
                sockets.add(socket);
                workers.execute(() -> serve(socket));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            socket.setSoTimeout(idleTimeoutMillis);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            while (true) {
                String requestLine = readLine(in);
                if (requestLine == null) {
                    return;
                }
                if (requestLine.isEmpty()) {
                    continue;
                }
                Received request = readRequest(requestLine, in);
                received.add(request);
                Response response = handler.apply(request);
                byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
                String acceptEncoding = request.header("Accept-Encoding");
                boolean compress = response.gzip() && acceptEncoding != null && acceptEncoding.contains("gzip");
                if (compress) {
                    body = gzip(body);
                }
                String head = "HTTP/1.1 " + response.status() + " X\r\n"
                        + "Content-Type: application/json\r\n"
                        + (compress ? "Content-Encoding: gzip\r\n" : "")
                        + "Content-Length: " + body.length + "\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
            }
        } catch (SocketTimeoutException e) {
            // 쉬는 시간이 idleTimeout을 넘었다 — 연결을 닫는다(try-with-resources).
        } catch (IOException e) {
            // 클라이언트가 닫았거나 서버를 닫는 중.
        }
    }

    private static Received readRequest(String requestLine, InputStream in) throws IOException {
        String[] parts = requestLine.split(" ");
        String target = parts[1];
        int q = target.indexOf('?');
        String path = q < 0 ? target : target.substring(0, q);
        String query = q < 0 ? null : target.substring(q + 1);
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            // 같은 이름이 여러 줄이면 쉼표로 잇는다(HTTP 규칙).
            headers.merge(line.substring(0, colon).trim(), line.substring(colon + 1).trim(), (a, b) -> a + ", " + b);
        }
        byte[] body;
        if (headers.containsKey("Content-Length")) {
            body = in.readNBytes(Integer.parseInt(headers.get("Content-Length")));
        } else if ("chunked".equalsIgnoreCase(headers.get("Transfer-Encoding"))) {
            body = readChunked(in);
        } else {
            body = new byte[0];
        }
        return new Received(parts[0], path, query, Collections.unmodifiableMap(headers),
                new String(body, StandardCharsets.UTF_8));
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int size = Integer.parseInt(sizeLine.split(";")[0].trim(), 16);
            if (size == 0) {
                String trailer;
                while ((trailer = readLine(in)) != null && !trailer.isEmpty()) {
                    // 트레일러는 쓰지 않는다.
                }
                return body.toByteArray();
            }
            body.write(in.readNBytes(size));
            readLine(in);
        }
    }

    /** CRLF로 끝나는 한 줄. 연결이 끝났으면 null. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                return line.toString(StandardCharsets.UTF_8);
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(body);
        }
        return out.toByteArray();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 닫는 중 오류는 무시한다.
        }
    }

    private static KeyStore loadKeyStore() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = CountingHttpsServer.class.getResourceAsStream("/tls/local-test.p12")) {
            keyStore.load(in, PASSWORD);
        }
        return keyStore;
    }
}

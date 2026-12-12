import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * T85 연결 재사용 측정 도구. API 키를 넣지 않는다 — Google은 403, 카카오는 401로 끝나 과금·한도와 무관하다.
 *
 * 실행(JDK 21 단일 파일):
 *   java ConnectionProbe.java client urlconn google 1 5 10 30 60
 *   java ConnectionProbe.java client jdk google 1 5 10 30 60
 *   java -Djdk.httpclient.keepalive.timeout=600 ConnectionProbe.java client jdk google 60 120 240
 *   java ConnectionProbe.java idle google 30 60 120 240 300 600
 *
 * client: 요청 하나 → N초 쉼 → 요청 하나를 간격마다 반복하고, 두 번째 요청이 새 TLS 연결을 맺었는지(SSLContext에서 센 수)와 걸린 시간을 찍는다.
 * idle: TLS 소켓을 직접 열어 요청 → N초 쉼 → 같은 소켓으로 다시 요청해 서버가 연결을 살려 뒀는지 본다(간격마다 스레드 하나, 동시에).
 */
public class ConnectionProbe {

    static final AtomicInteger NEW_CONNECTIONS = new AtomicInteger();
    static int pingSeconds = 0;
    static boolean warm = false;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if (mode.equals("client")) {
            String client = args[1];
            String target = args[2];
            List<Integer> intervals = new ArrayList<>();
            for (int i = 3; i < args.length; i++) {
                if (args[i].startsWith("--keepalive=")) {
                    // 서버 main()처럼 코드에서 정한다(HttpClient를 처음 쓰기 전).
                    System.setProperty("jdk.httpclient.keepalive.timeout", args[i].substring("--keepalive=".length()));
                } else if (args[i].startsWith("--ping=")) {
                    pingSeconds = Integer.parseInt(args[i].substring("--ping=".length()));
                } else if (args[i].equals("--warm")) {
                    warm = true;
                } else {
                    intervals.add(Integer.parseInt(args[i]));
                }
            }
            runClient(client, target, intervals);
        } else if (mode.equals("phases")) {
            String target = args[1];
            int rounds = Integer.parseInt(args[2]);
            for (int i = 0; i < rounds; i++) {
                phases(target);
            }
        } else if (mode.equals("headers")) {
            String target = args[1];
            try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host(target), 443)) {
                socket.setSoTimeout(10_000);
                String request = target.equals("google")
                        ? "POST " + path(target) + " HTTP/1.1\r\nHost: " + host(target) + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}"
                        : "GET " + path(target) + " HTTP/1.1\r\nHost: " + host(target) + "\r\n\r\n";
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                System.out.println(readHead(socket.getInputStream()));
            }
        } else if (mode.equals("idle")) {
            String target = args[1];
            List<Thread> threads = new ArrayList<>();
            for (int i = 2; i < args.length; i++) {
                int seconds = Integer.parseInt(args[i]);
                Thread t = new Thread(() -> idleProbe(target, seconds));
                t.start();
                threads.add(t);
            }
            for (Thread t : threads) {
                t.join();
            }
        }
    }

    static String host(String target) {
        return target.equals("google") ? "places.googleapis.com" : "dapi.kakao.com";
    }

    static String path(String target) {
        return target.equals("google") ? "/v1/places:searchNearby" : "/v2/local/search/keyword.json?query=probe";
    }

    // ---- client 모드 ----

    interface Caller {
        int call() throws Exception;
    }

    static void runClient(String client, String target, List<Integer> intervals) throws Exception {
        SSLContext ssl = countingContext();
        String url = "https://" + host(target) + path(target);
        Caller caller;
        HttpClient http = null;
        if (client.equals("urlconn")) {
            SSLSocketFactory factory = ssl.getSocketFactory();
            caller = () -> urlConnCall(url, target, factory);
        } else {
            http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .sslContext(ssl)
                    .build();
            HttpClient pooled = http;
            caller = () -> jdkCall(pooled, url, target);
        }
        System.out.printf("client=%s target=%s http.keepAlive.time=%s jdk.httpclient.keepalive.timeout=%s warm=%s ping=%ds%n",
                client, target, System.getProperty("http.keepAlive.time"), System.getProperty("jdk.httpclient.keepalive.timeout"),
                warm, pingSeconds);
        if (warm && http != null) {
            // 서버의 ExternalConnectionWarmup과 같은 요청: 키 없이 기본 주소(/)에 GET.
            HttpClient pooled = http;
            Caller warmUp = () -> pooled.send(HttpRequest.newBuilder(URI.create("https://" + host(target) + "/"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            timed(warmUp, "warm-up(GET /)");
            if (pingSeconds > 0) {
                Thread ping = new Thread(() -> {
                    while (true) {
                        try {
                            Thread.sleep(pingSeconds * 1000L);
                            warmUp.call();
                        } catch (Exception e) {
                            return;
                        }
                    }
                });
                ping.setDaemon(true);
                ping.start();
            }
            Thread.sleep(2000);
            timed(caller, "예열 뒤 첫 호출");
        } else {
            timed(caller, "cold(첫 호출)");
        }
        for (int i = 0; i < 3; i++) {
            timed(caller, "back-to-back");
        }
        for (int interval : intervals) {
            timed(caller, "before-gap");
            Thread.sleep(interval * 1000L);
            timed(caller, "gap=" + interval + "s");
        }
    }

    static void timed(Caller caller, String label) throws Exception {
        int before = NEW_CONNECTIONS.get();
        long start = System.nanoTime();
        int status = caller.call();
        long ms = (System.nanoTime() - start) / 1_000_000;
        boolean fresh = NEW_CONNECTIONS.get() > before;
        System.out.printf("%-14s status=%d %4dms %s%n", label, status, ms, fresh ? "NEW" : "reused");
    }

    static int urlConnCall(String url, String target, SSLSocketFactory factory) throws IOException {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(url).openConnection();
        conn.setSSLSocketFactory(factory);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(5000);
        if (target.equals("google")) {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write("{}".getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in != null) {
            in.readAllBytes();
            in.close();
        }
        return status;
    }

    static int jdkCall(HttpClient http, String url, String target) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
        if (target.equals("google")) {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** 새 TLS 연결(소켓 또는 엔진)을 만들 때마다 수를 세는 SSLContext. */
    static SSLContext countingContext() throws Exception {
        SSLContext real = SSLContext.getInstance("TLS");
        real.init(null, null, null);
        SSLSocketFactory realFactory = real.getSocketFactory();
        SSLSocketFactory counting = new SSLSocketFactory() {
            public String[] getDefaultCipherSuites() {
                return realFactory.getDefaultCipherSuites();
            }

            public String[] getSupportedCipherSuites() {
                return realFactory.getSupportedCipherSuites();
            }

            public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
                NEW_CONNECTIONS.incrementAndGet();
                return realFactory.createSocket(s, host, port, autoClose);
            }

            public Socket createSocket(String host, int port) throws IOException {
                NEW_CONNECTIONS.incrementAndGet();
                return realFactory.createSocket(host, port);
            }

            public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
                NEW_CONNECTIONS.incrementAndGet();
                return realFactory.createSocket(host, port, local, localPort);
            }

            public Socket createSocket(InetAddress host, int port) throws IOException {
                NEW_CONNECTIONS.incrementAndGet();
                return realFactory.createSocket(host, port);
            }

            public Socket createSocket(InetAddress address, int port, InetAddress local, int localPort) throws IOException {
                NEW_CONNECTIONS.incrementAndGet();
                return realFactory.createSocket(address, port, local, localPort);
            }
        };
        SSLContextSpi spi = new SSLContextSpi() {
            protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) {
            }

            protected SSLSocketFactory engineGetSocketFactory() {
                return counting;
            }

            protected SSLServerSocketFactory engineGetServerSocketFactory() {
                return real.getServerSocketFactory();
            }

            protected SSLEngine engineCreateSSLEngine() {
                NEW_CONNECTIONS.incrementAndGet();
                return real.createSSLEngine();
            }

            protected SSLEngine engineCreateSSLEngine(String host, int port) {
                NEW_CONNECTIONS.incrementAndGet();
                return real.createSSLEngine(host, port);
            }

            protected SSLSessionContext engineGetServerSessionContext() {
                return real.getServerSessionContext();
            }

            protected SSLSessionContext engineGetClientSessionContext() {
                return real.getClientSessionContext();
            }

            protected SSLParameters engineGetDefaultSSLParameters() {
                return real.getDefaultSSLParameters();
            }

            protected SSLParameters engineGetSupportedSSLParameters() {
                return real.getSupportedSSLParameters();
            }
        };
        return new SSLContext(spi, real.getProvider(), "TLS") {
        };
    }

    // ---- phases 모드: 새 연결의 단계별 시간(DNS·TCP·TLS·첫 바이트)과 같은 소켓 재사용 요청 시간 ----

    static void phases(String target) throws Exception {
        String host = host(target);
        long t0 = System.nanoTime();
        InetAddress address = InetAddress.getByName(host);
        long t1 = System.nanoTime();
        Socket plain = new Socket();
        plain.connect(new java.net.InetSocketAddress(address, 443), 3000);
        long t2 = System.nanoTime();
        SSLSocket socket = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, host, 443, true);
        socket.setSoTimeout(10_000);
        socket.startHandshake();
        long t3 = System.nanoTime();
        int status = rawRequest(socket, target);
        long t4 = System.nanoTime();
        rawRequest(socket, target);
        long t5 = System.nanoTime();
        socket.close();
        System.out.printf("phases target=%s status=%d dns=%dms tcp=%dms tls=%dms request=%dms 새연결합계=%dms | 재사용요청=%dms%n",
                target, status, ms(t0, t1), ms(t1, t2), ms(t2, t3), ms(t3, t4), ms(t0, t4), ms(t4, t5));
    }

    static long ms(long from, long to) {
        return (to - from) / 1_000_000;
    }

    // ---- idle 모드: 서버가 쉬는 연결을 얼마나 살려 두나 ----

    static void idleProbe(String target, int seconds) {
        String host = host(target);
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, 443)) {
            socket.setSoTimeout(10_000);
            int first = rawRequest(socket, target);
            Thread.sleep(seconds * 1000L);
            String second;
            try {
                second = "status=" + rawRequest(socket, target) + " → 서버가 연결을 유지함";
            } catch (IOException e) {
                second = "실패(" + e.getClass().getSimpleName() + ": " + e.getMessage() + ") → 서버가 연결을 닫음";
            }
            System.out.printf("idle target=%s gap=%ds first=%d second=%s%n", target, seconds, first, second);
        } catch (Exception e) {
            System.out.printf("idle target=%s gap=%ds error=%s%n", target, seconds, e);
        }
    }

    static int rawRequest(SSLSocket socket, String target) throws IOException {
        String host = host(target);
        String request;
        if (target.equals("google")) {
            request = "POST " + path(target) + " HTTP/1.1\r\nHost: " + host
                    + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}";
        } else {
            request = "GET " + path(target) + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n";
        }
        OutputStream out = socket.getOutputStream();
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        String head = readHead(in);
        int status = Integer.parseInt(head.substring(9, 12));
        String lower = head.toLowerCase();
        int cl = lower.indexOf("content-length:");
        if (cl >= 0) {
            int end = lower.indexOf("\r\n", cl);
            int length = Integer.parseInt(head.substring(cl + 15, end).trim());
            in.readNBytes(length);
        } else if (lower.contains("transfer-encoding: chunked")) {
            while (true) {
                String sizeLine = readLine(in);
                int size = Integer.parseInt(sizeLine.split(";")[0].trim(), 16);
                if (size == 0) {
                    readLine(in);
                    break;
                }
                in.readNBytes(size);
                readLine(in);
            }
        }
        return status;
    }

    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("연결 끊김(EOF)");
            }
            buf.write(b);
            matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return buf.toString(StandardCharsets.US_ASCII);
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0 && b != '\n') {
            if (b != '\r') {
                buf.write(b);
            }
        }
        return buf.toString(StandardCharsets.US_ASCII);
    }
}

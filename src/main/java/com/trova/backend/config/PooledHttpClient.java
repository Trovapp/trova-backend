package com.trova.backend.config;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;

/**
 * 외부 API(Google Places·카카오 로컬)용으로 연결을 오래 두고 다시 쓰는 HTTP 클라이언트(T85).
 *
 * 예전 SimpleClientHttpRequestFactory(HttpURLConnection)는 서버가 Keep-Alive 헤더를 주지 않으면 쉬는 연결을 5초만 둔다.
 * 요청 간격이 그보다 길면 매번 TCP+TLS를 새로 맺어 Google 근처 검색이 약 75ms → 160~320ms로 늘었다
 * (docs/monitoring/2026-12-12-external-connection-reuse). JDK HttpClient는 클라이언트마다 연결 풀을 두고 쉬는 연결을
 * jdk.httpclient.keepalive.timeout(JDK 21 기본 30초)까지 둔다. 새 의존성이 없다.
 *
 * HTTP/1.1로 고정한다 — Gemini 호출을 HTTP/2로 바꿨을 때 운영(Oracle)에서만 전부 시간 초과였던 기록이 있어(SpringAiConfig, #253)
 * 예전과 같은 프로토콜을 유지한다. 리다이렉트는 따라가지 않는다(두 API 모두 리다이렉트를 주지 않는다).
 */
public final class PooledHttpClient {

    private PooledHttpClient() {
    }

    public static HttpClient create(Duration connectTimeout) {
        try {
            return create(connectTimeout, SSLContext.getDefault());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("기본 TLS 설정을 읽지 못했습니다", e);
        }
    }

    /** 테스트에서 로컬 HTTPS 시험 서버의 인증서를 믿게 할 때 SSLContext를 넘긴다. */
    public static HttpClient create(Duration connectTimeout, SSLContext sslContext) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(sslContext)
                .build();
    }

    /** RestClient에 넘길 요청 팩토리. 읽기 제한은 응답을 받을 때까지의 제한으로 걸린다. */
    public static ClientHttpRequestFactory requestFactory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    /**
     * 같은 연결 풀에 연결을 하나 맺어 둔다. API 키·인증 헤더 없이 기본 주소(/)에 GET을 보내므로 서버는 403·404 등으로 거절하고
     * 과금·호출 한도에 잡히지 않는다. 상태 코드를 돌려준다.
     */
    public static int warmUp(HttpClient httpClient, String baseUrl, Duration timeout) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/"))
                .timeout(timeout)
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}

package com.trova.backend.geocoding;

import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.config.WarmableConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

@Component
public class KakaoLocalApiClientImpl implements KakaoLocalApiClient, WarmableConnection {

    private static final Logger log = LoggerFactory.getLogger(KakaoLocalApiClientImpl.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BASE_DELAY_MILLIS = 500;

    static final String BASE_URL = "https://dapi.kakao.com";

    private final RestClient restClient;
    private final HttpClient httpClient;
    private final String baseUrl;

    // 연결을 다시 쓰는 JDK HttpClient(T85) — 예전 HttpURLConnection은 쉬는 연결을 5초만 둬 요청마다 TCP+TLS를 새로 맺었다.
    @Autowired
    public KakaoLocalApiClientImpl(@Value("${app.kakao.rest-api-key}") String restApiKey) {
        this(restApiKey, BASE_URL, PooledHttpClient.create(CONNECT_TIMEOUT));
    }

    /** 테스트에서 로컬 HTTPS 시험 서버를 가리킬 때 쓴다. */
    KakaoLocalApiClientImpl(String restApiKey, String baseUrl, HttpClient httpClient) {
        this.httpClient = httpClient;
        this.baseUrl = baseUrl;
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "KakaoAK " + restApiKey)
                .requestFactory(PooledHttpClient.requestFactory(httpClient, READ_TIMEOUT))
                .build();
    }

    @Override
    public String connectionName() {
        return "카카오 로컬";
    }

    // 인증 헤더가 붙는 restClient를 쓰지 않고 같은 연결 풀의 httpClient로 키 없이 보낸다 — 404로 끝나 한도에 잡히지 않는다.
    @Override
    public int warmUpConnection() throws IOException, InterruptedException {
        return PooledHttpClient.warmUp(httpClient, baseUrl, READ_TIMEOUT);
    }

    @Override
    public KakaoKeywordSearchResponse searchKeyword(String query) {
        return withRetry(query, () -> doSearchKeyword(query));
    }

    @Override
    public KakaoAddressSearchResponse searchAddress(String query) {
        return withRetry(query, () -> restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/v2/local/search/address.json")
                        .queryParam("query", query)
                        .build())
                .retrieve()
                .body(KakaoAddressSearchResponse.class));
    }

    @Override
    public KakaoKeywordSearchResponse searchKeywordNear(String query, double x, double y, int radiusMeters) {
        return withRetry(query, () -> restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/v2/local/search/keyword.json")
                        .queryParam("query", query)
                        .queryParam("x", x)
                        .queryParam("y", y)
                        .queryParam("radius", radiusMeters)
                        .queryParam("sort", "distance")
                        .build())
                .retrieve()
                .body(KakaoKeywordSearchResponse.class));
    }

    private <T> T withRetry(String query, Supplier<T> call) {
        RuntimeException lastFailure = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return call.get();
            } catch (HttpClientErrorException.TooManyRequests
                     | HttpServerErrorException
                     | ResourceAccessException e) {
                lastFailure = e;
                if (attempt == MAX_ATTEMPTS - 1) {
                    break;
                }
                long delay = RETRY_BASE_DELAY_MILLIS * (attempt + 1);
                log.warn("카카오 로컬 API 일시 오류(query={}, {}/{}): {} — {}ms 후 재시도",
                        query, attempt + 1, MAX_ATTEMPTS, e.getMessage(), delay);
                sleep(delay);
            }
        }

        throw lastFailure;
    }

    private KakaoKeywordSearchResponse doSearchKeyword(String query) {
        return restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/v2/local/search/keyword.json")
                        .queryParam("query", query)
                        .build())
                .retrieve()
                .body(KakaoKeywordSearchResponse.class);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("카카오 로컬 API 재시도 대기 중 인터럽트", e);
        }
    }
}

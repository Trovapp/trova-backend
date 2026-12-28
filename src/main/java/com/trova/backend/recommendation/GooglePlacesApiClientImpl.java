package com.trova.backend.recommendation;

import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.config.WarmableConnection;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import com.trova.backend.shipandping.RequestIoTime;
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
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Component
public class GooglePlacesApiClientImpl implements GooglePlacesApiClient, WarmableConnection {

    private static final Logger log = LoggerFactory.getLogger(GooglePlacesApiClientImpl.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BASE_DELAY_MILLIS = 500;
    private static final int MAX_RESULT_COUNT = 20;

    // 비용을 낮은 티어(Basic + Pro Data)로만 유지하려고 최소 필드만 요청한다.
    // editorialSummary 등 Enterprise 티어 필드는 의도적으로 뺐다.
    private static final String SEARCH_FIELD_MASK = String.join(",",
            "places.id", "places.displayName", "places.types", "places.rating",
            "places.userRatingCount", "places.priceLevel", "places.location", "places.formattedAddress");

    // reviews는 Enterprise + Atmosphere 티어라 유료 — getDetails()에서만 요청한다.
    // 요청은 그 안의 가장 높은 티어 하나로 과금되므로, Enterprise 티어인 전화번호를 같은 요청에 더해도 비용은 같다(#99).
    private static final String DETAILS_FIELD_MASK = "id,reviews,nationalPhoneNumber";
    // 리뷰 요약이 이미 저장된 장소에 전화번호만 채울 때(Enterprise 티어, Atmosphere보다 낮음). 장소당 한 번만 부른다.
    private static final String PHONE_FIELD_MASK = "id,nationalPhoneNumber";

    static final String BASE_URL = "https://places.googleapis.com";

    static final String MONTHLY_CAP_MESSAGE = "이번 달 장소 검색 사용량이 모두 찼어요. 다음 달에 다시 시도해주세요.";

    private final RestClient restClient;
    private final HttpClient httpClient;
    private final String baseUrl;
    // 서버 전체 월 상한(ADR 0079). null이면 세지 않는다(단위 테스트).
    private final GooglePlacesMonthlyCap monthlyCap;

    // 연결을 다시 쓰는 JDK HttpClient(T85) — 예전 HttpURLConnection은 쉬는 연결을 5초만 둬 요청마다 TCP+TLS를 새로 맺었다.
    @Autowired
    public GooglePlacesApiClientImpl(@Value("${app.google.places-api-key}") String apiKey, GooglePlacesMonthlyCap monthlyCap) {
        this(apiKey, BASE_URL, PooledHttpClient.create(CONNECT_TIMEOUT), READ_TIMEOUT, monthlyCap);
    }

    /** 테스트에서 로컬 HTTPS 시험 서버를 가리킬 때 쓴다. */
    GooglePlacesApiClientImpl(String apiKey, String baseUrl, HttpClient httpClient) {
        this(apiKey, baseUrl, httpClient, READ_TIMEOUT, null);
    }

    GooglePlacesApiClientImpl(String apiKey, String baseUrl, HttpClient httpClient, Duration readTimeout,
                              GooglePlacesMonthlyCap monthlyCap) {
        this.httpClient = httpClient;
        this.baseUrl = baseUrl;
        this.monthlyCap = monthlyCap;
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("X-Goog-Api-Key", apiKey)
                .requestFactory(PooledHttpClient.requestFactory(httpClient, readTimeout))
                .build();
    }

    @Override
    public String connectionName() {
        return "Google Places";
    }

    // 키 헤더가 붙는 restClient를 쓰지 않고 같은 연결 풀의 httpClient로 키 없이 보낸다 — 과금되지 않는다.
    @Override
    public int warmUpConnection() throws IOException, InterruptedException {
        return PooledHttpClient.warmUp(httpClient, baseUrl, READ_TIMEOUT);
    }

    @Override
    public GooglePlacesNearbySearchResponse searchNearby(double latitude, double longitude, double radiusMeters) {
        return searchNearby(latitude, longitude, radiusMeters, null);
    }

    @Override
    public GooglePlacesNearbySearchResponse searchNearby(
            double latitude, double longitude, double radiusMeters, String includedType
    ) {
        return withRetry(() -> doSearchNearby(latitude, longitude, radiusMeters, includedType));
    }

    @Override
    public GooglePlacesNearbySearchResponse searchText(String query) {
        return withRetry(() -> doSearchText(query));
    }

    @Override
    public GooglePlacesDetailsResponse getDetails(String googlePlaceId) {
        return withRetry(() -> doGetDetails(googlePlaceId, DETAILS_FIELD_MASK));
    }

    @Override
    public GooglePlacesDetailsResponse getPhone(String googlePlaceId) {
        return withRetry(() -> doGetDetails(googlePlaceId, PHONE_FIELD_MASK));
    }

    private static final String HOURS_SEARCH_FIELD_MASK = "places.id,places.displayName,places.location,places.regularOpeningHours";

    @Override
    public GooglePlacesHoursResponse searchTextWithHours(
            String query, double latitude, double longitude, double radiusMeters
    ) {
        Map<String, Object> body = Map.of(
                "textQuery", query,
                "maxResultCount", 5,
                "languageCode", "ko",
                "regionCode", "KR",
                "locationBias", Map.of("circle", Map.of(
                        "center", Map.of("latitude", latitude, "longitude", longitude),
                        "radius", radiusMeters)));
        return withRetry(() -> restClient.post()
                .uri("/v1/places:searchText")
                .header("X-Goog-FieldMask", HOURS_SEARCH_FIELD_MASK)
                .body(body)
                .retrieve()
                .body(GooglePlacesHoursResponse.class));
    }

    private <T> T withRetry(Supplier<T> call) {
        RuntimeException lastFailure = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            // 보내는 요청마다 한 번씩 잡는다. 다시 보낸 요청도 구글이 받으면 과금된다.
            if (monthlyCap != null && !monthlyCap.tryReserve()) {
                log.warn("Google Places 월 상한에 닿아 보내지 않음(앞선 시도 {}회)", attempt);
                throw new QuotaExceededException(MONTHLY_CAP_MESSAGE);
            }
            try {
                return RequestIoTime.googlePlacesCall(call);
            } catch (HttpClientErrorException.TooManyRequests
                     | HttpServerErrorException
                     | ResourceAccessException e) {
                lastFailure = e;
                if (attempt == MAX_ATTEMPTS - 1 || !retryable(e)) {
                    break;
                }
                long delay = RETRY_BASE_DELAY_MILLIS * (attempt + 1);
                log.warn("Google Places API 일시 오류({}/{}): {} — {}ms 후 재시도",
                        attempt + 1, MAX_ATTEMPTS, e.getMessage(), delay);
                sleep(delay);
            }
        }

        throw lastFailure;
    }

    /**
     * 다시 보내도 되는 실패인지. 429·5xx는 구글이 처리하지 않았다는 응답이라 다시 보낸다.
     * 연결 오류는 연결을 맺지 못했을 때(연결 거부·연결 시간 초과·주소 찾기 실패)만 다시 보낸다. 요청이 나간 뒤의 읽기 시간 초과나
     * 끊김은 구글이 이미 처리해 과금했을 수 있어 다시 보내지 않는다(같은 검색이 세 번 과금될 수 있었다).
     */
    static boolean retryable(RuntimeException e) {
        if (!(e instanceof ResourceAccessException)) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                    || t instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    private GooglePlacesNearbySearchResponse doSearchNearby(
            double latitude, double longitude, double radiusMeters, String includedType
    ) {
        Map<String, Object> body = new HashMap<>(Map.of(
                "maxResultCount", MAX_RESULT_COUNT,
                "languageCode", "ko",
                "regionCode", "KR",
                "locationRestriction", Map.of(
                        "circle", Map.of(
                                "center", Map.of("latitude", latitude, "longitude", longitude),
                                "radius", radiusMeters
                        )
                )
        ));
        if (includedType != null) {
            body.put("includedTypes", List.of(includedType));
        }

        return restClient.post()
                .uri("/v1/places:searchNearby")
                .header("X-Goog-FieldMask", SEARCH_FIELD_MASK)
                .body(body)
                .retrieve()
                .body(GooglePlacesNearbySearchResponse.class);
    }

    private GooglePlacesNearbySearchResponse doSearchText(String query) {
        Map<String, Object> body = Map.of(
                "textQuery", query,
                "maxResultCount", MAX_RESULT_COUNT,
                "languageCode", "ko",
                "regionCode", "KR"
        );

        return restClient.post()
                .uri("/v1/places:searchText")
                .header("X-Goog-FieldMask", SEARCH_FIELD_MASK)
                .body(body)
                .retrieve()
                .body(GooglePlacesNearbySearchResponse.class);
    }

    private GooglePlacesDetailsResponse doGetDetails(String googlePlaceId, String fieldMask) {
        return restClient.get()
                .uri("/v1/places/{id}?languageCode=ko&regionCode=KR", googlePlaceId)
                .header("X-Goog-FieldMask", fieldMask)
                .retrieve()
                .body(GooglePlacesDetailsResponse.class);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Google Places API 재시도 대기 중 인터럽트", e);
        }
    }
}

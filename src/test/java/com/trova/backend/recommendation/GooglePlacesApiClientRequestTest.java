package com.trova.backend.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.service.DailyQuotaService.QuotaExceededException;
import com.trova.backend.support.CountingHttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 회귀(T85): 클라이언트 전송을 HttpURLConnection에서 JDK HttpClient로 바꿔도 보내는 요청(메서드·경로·키·FieldMask·Content-Type·본문),
 * 응답 해석, 오류 상태 처리(429·5xx 재시도, 그 밖의 4xx 즉시 실패)가 그대로인지 로컬 HTTPS 시험 서버로 요청을 받아 고정한다.
 */
class GooglePlacesApiClientRequestTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SEARCH_FIELD_MASK = "places.id,places.displayName,places.types,places.rating,"
            + "places.userRatingCount,places.priceLevel,places.location,places.formattedAddress";

    private CountingHttpsServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    private GooglePlacesApiClientImpl client(Function<CountingHttpsServer.Received, CountingHttpsServer.Response> handler)
            throws Exception {
        server = new CountingHttpsServer(handler, Duration.ZERO);
        return new GooglePlacesApiClientImpl("test-key", server.baseUrl(),
                PooledHttpClient.create(Duration.ofSeconds(3), CountingHttpsServer.clientSslContext()));
    }

    private GooglePlacesApiClientImpl client(String responseJson) throws Exception {
        return client(request -> CountingHttpsServer.Response.json(responseJson));
    }

    @Test
    void 근처_검색은_키와_FieldMask와_JSON_본문으로_POST하고_응답을_읽는다() throws Exception {
        GooglePlacesApiClientImpl client = client("""
                {"places":[{"id":"p1","displayName":{"text":"해운대 카페","languageCode":"ko"},"types":["cafe","food"],
                "rating":4.5,"userRatingCount":120,"priceLevel":"PRICE_LEVEL_MODERATE",
                "location":{"latitude":35.15,"longitude":129.16},"formattedAddress":"부산 해운대구"}]}
                """);

        GooglePlacesNearbySearchResponse response = client.searchNearby(37.5, 127.0, 500.0, "cafe");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/places:searchNearby");
        assertThat(request.query()).isNull();
        assertThat(request.googApiKey()).isEqualTo("test-key");
        assertThat(request.header("X-Goog-FieldMask")).isEqualTo(SEARCH_FIELD_MASK);
        assertThat(request.header("Content-Type")).isEqualTo("application/json");
        assertThat(JSON.readTree(request.body())).isEqualTo(JSON.readTree("""
                {"maxResultCount":20,"languageCode":"ko","regionCode":"KR","includedTypes":["cafe"],
                "locationRestriction":{"circle":{"center":{"latitude":37.5,"longitude":127.0},"radius":500.0}}}
                """));

        assertThat(response.places()).hasSize(1);
        GooglePlacesNearbySearchResponse.Place place = response.places().get(0);
        assertThat(place.id()).isEqualTo("p1");
        assertThat(place.displayName().text()).isEqualTo("해운대 카페");
        assertThat(place.types()).containsExactly("cafe", "food");
        assertThat(place.rating()).isEqualTo(4.5);
        assertThat(place.userRatingCount()).isEqualTo(120);
        assertThat(place.priceLevel()).isEqualTo("PRICE_LEVEL_MODERATE");
        assertThat(place.location().latitude()).isEqualTo(35.15);
        assertThat(place.location().longitude()).isEqualTo(129.16);
        assertThat(place.formattedAddress()).isEqualTo("부산 해운대구");
    }

    @Test
    void 종류_없이_근처_검색하면_includedTypes를_보내지_않는다() throws Exception {
        GooglePlacesApiClientImpl client = client("{}");

        GooglePlacesNearbySearchResponse response = client.searchNearby(37.5, 127.0, 300.0);

        JsonNode body = JSON.readTree(server.received().get(0).body());
        assertThat(body.has("includedTypes")).isFalse();
        assertThat(body.get("maxResultCount").asInt()).isEqualTo(20);
        assertThat(response.places()).isNull();
    }

    @Test
    void 텍스트_검색은_검색어를_JSON_본문으로_보낸다() throws Exception {
        GooglePlacesApiClientImpl client = client("{\"places\":[{\"id\":\"p2\"}]}");

        GooglePlacesNearbySearchResponse response = client.searchText("부산 \"돼지국밥\" & 밀면");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/places:searchText");
        assertThat(request.header("X-Goog-FieldMask")).isEqualTo(SEARCH_FIELD_MASK);
        assertThat(request.header("Content-Type")).isEqualTo("application/json");
        assertThat(JSON.readTree(request.body())).isEqualTo(JSON.readTree("""
                {"textQuery":"부산 \\"돼지국밥\\" & 밀면","maxResultCount":20,"languageCode":"ko","regionCode":"KR"}
                """));
        assertThat(response.places()).extracting(GooglePlacesNearbySearchResponse.Place::id).containsExactly("p2");
    }

    @Test
    void 상세_조회는_GET과_리뷰_FieldMask로_보내고_리뷰와_전화번호를_읽는다() throws Exception {
        GooglePlacesApiClientImpl client = client("""
                {"id":"ChIJabc","nationalPhoneNumber":"051-123-4567",
                "reviews":[{"text":{"text":"맛있어요","languageCode":"ko"},"rating":5}]}
                """);

        GooglePlacesDetailsResponse response = client.getDetails("ChIJabc");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/v1/places/ChIJabc");
        assertThat(request.query()).isEqualTo("languageCode=ko&regionCode=KR");
        assertThat(request.googApiKey()).isEqualTo("test-key");
        assertThat(request.header("X-Goog-FieldMask")).isEqualTo("id,reviews,nationalPhoneNumber");
        assertThat(request.header("Content-Type")).isNull();
        assertThat(request.body()).isEmpty();
        assertThat(response.id()).isEqualTo("ChIJabc");
        assertThat(response.nationalPhoneNumber()).isEqualTo("051-123-4567");
        assertThat(response.reviews()).hasSize(1);
        assertThat(response.reviews().get(0).text().text()).isEqualTo("맛있어요");
        assertThat(response.reviews().get(0).rating()).isEqualTo(5);
    }

    @Test
    void 전화번호_조회는_전화번호_FieldMask만_보낸다() throws Exception {
        GooglePlacesApiClientImpl client = client("{\"id\":\"ChIJabc\",\"nationalPhoneNumber\":\"02-000-0000\"}");

        GooglePlacesDetailsResponse response = client.getPhone("ChIJabc");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/v1/places/ChIJabc");
        assertThat(request.header("X-Goog-FieldMask")).isEqualTo("id,nationalPhoneNumber");
        assertThat(response.nationalPhoneNumber()).isEqualTo("02-000-0000");
        assertThat(response.reviews()).isNull();
    }

    @Test
    void 영업시간_검색은_위치_편향과_영업시간_FieldMask로_보내고_영업시간을_읽는다() throws Exception {
        GooglePlacesApiClientImpl client = client("""
                {"places":[{"id":"p3","displayName":{"text":"국밥집"},"location":{"latitude":35.1,"longitude":129.0},
                "regularOpeningHours":{"periods":[{"open":{"day":1,"hour":9,"minute":0},"close":{"day":1,"hour":21,"minute":30}}]}}]}
                """);

        GooglePlacesHoursResponse response = client.searchTextWithHours("국밥집", 35.1, 129.0, 2000.0);

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/places:searchText");
        assertThat(request.header("X-Goog-FieldMask"))
                .isEqualTo("places.id,places.displayName,places.location,places.regularOpeningHours");
        assertThat(request.header("Content-Type")).isEqualTo("application/json");
        assertThat(JSON.readTree(request.body())).isEqualTo(JSON.readTree("""
                {"textQuery":"국밥집","maxResultCount":5,"languageCode":"ko","regionCode":"KR",
                "locationBias":{"circle":{"center":{"latitude":35.1,"longitude":129.0},"radius":2000.0}}}
                """));
        GooglePlacesHoursResponse.Place place = response.places().get(0);
        assertThat(place.displayName().text()).isEqualTo("국밥집");
        GooglePlacesHoursResponse.Period period = place.regularOpeningHours().periods().get(0);
        assertThat(List.of(period.open().day(), period.open().hour(), period.close().hour(), period.close().minute()))
                .containsExactly(1, 9, 21, 30);
    }

    @Test
    void 서버가_gzip으로_압축한_응답도_풀어서_읽는다() throws Exception {
        // JDK HttpClient 쪽 요청 팩토리(Spring 7)는 Accept-Encoding: gzip, deflate를 보내므로 Google이 압축해 답할 수 있다.
        GooglePlacesApiClientImpl client = client(request -> CountingHttpsServer.Response.gzipJson(
                "{\"places\":[{\"id\":\"p9\",\"displayName\":{\"text\":\"압축 응답\"}}]}"));

        GooglePlacesNearbySearchResponse response = client.searchNearby(37.5, 127.0, 500.0);

        assertThat(response.places().get(0).displayName().text()).isEqualTo("압축 응답");
    }

    @Test
    void 요청_한도_초과_429는_다시_시도해_성공한다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        GooglePlacesApiClientImpl client = client(request -> calls.incrementAndGet() == 1
                ? new CountingHttpsServer.Response(429, "{\"error\":{\"code\":429}}")
                : CountingHttpsServer.Response.json("{\"places\":[{\"id\":\"p1\"}]}"));

        GooglePlacesNearbySearchResponse response = client.searchNearby(37.5, 127.0, 500.0);

        assertThat(server.received()).hasSize(2);
        assertThat(response.places()).extracting(GooglePlacesNearbySearchResponse.Place::id).containsExactly("p1");
    }

    @Test
    void 서버_오류가_세_번_계속되면_세_번_시도하고_서버_오류를_던진다() throws Exception {
        GooglePlacesApiClientImpl client = client(request -> new CountingHttpsServer.Response(503, "{}"));

        assertThatThrownBy(() -> client.getDetails("ChIJabc"))
                .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class);
        assertThat(server.received()).hasSize(3);
    }

    @Test
    void 키_오류_403은_다시_시도하지_않고_바로_던진다() throws Exception {
        GooglePlacesApiClientImpl client = client(request -> new CountingHttpsServer.Response(403,
                "{\"error\":{\"code\":403,\"status\":\"PERMISSION_DENIED\"}}"));

        assertThatThrownBy(() -> client.searchText("카페"))
                .isInstanceOf(HttpClientErrorException.Forbidden.class)
                .hasMessageContaining("PERMISSION_DENIED");
        assertThat(server.received()).hasSize(1);
    }

    @Test
    void 잘못된_요청_400도_다시_시도하지_않는다() throws Exception {
        GooglePlacesApiClientImpl client = client(request -> new CountingHttpsServer.Response(400, "{}"));

        assertThatThrownBy(() -> client.searchNearby(37.5, 127.0, 500.0))
                .isInstanceOf(HttpClientErrorException.BadRequest.class);
        assertThat(server.received()).hasSize(1);
    }

    private GooglePlacesApiClientImpl client(Function<CountingHttpsServer.Received, CountingHttpsServer.Response> handler,
                                             Duration readTimeout, GooglePlacesMonthlyCap cap) throws Exception {
        server = new CountingHttpsServer(handler, Duration.ZERO);
        return new GooglePlacesApiClientImpl("test-key", server.baseUrl(),
                PooledHttpClient.create(Duration.ofSeconds(3), CountingHttpsServer.clientSslContext()), readTimeout, cap);
    }

    @Test
    void 읽기_시간_초과는_구글이_처리했을_수_있어_다시_보내지_않는다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        GooglePlacesApiClientImpl client = client(request -> {
            calls.incrementAndGet();
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return CountingHttpsServer.Response.json("{\"places\":[]}");
        }, Duration.ofMillis(300), null);

        assertThatThrownBy(() -> client.searchText("카페")).isInstanceOf(ResourceAccessException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void 월_상한에_닿으면_보내지_않고_한도_초과로_끝낸다() throws Exception {
        GooglePlacesMonthlyCap cap = mock(GooglePlacesMonthlyCap.class);
        when(cap.tryReserve()).thenReturn(false);
        AtomicInteger calls = new AtomicInteger();
        GooglePlacesApiClientImpl client = client(request -> {
            calls.incrementAndGet();
            return CountingHttpsServer.Response.json("{\"places\":[]}");
        }, Duration.ofSeconds(5), cap);

        assertThatThrownBy(() -> client.searchNearby(37.5, 127.0, 500.0))
                .isInstanceOf(QuotaExceededException.class)
                .hasMessage("이번 달 장소 검색 사용량이 모두 찼어요. 다음 달에 다시 시도해주세요.");
        assertThat(calls.get()).isZero();
    }

    @Test
    void 다시_보낸_요청도_월_상한에서_하나씩_센다() throws Exception {
        GooglePlacesMonthlyCap cap = mock(GooglePlacesMonthlyCap.class);
        when(cap.tryReserve()).thenReturn(true);
        AtomicInteger calls = new AtomicInteger();
        GooglePlacesApiClientImpl client = client(request -> calls.incrementAndGet() == 1
                ? new CountingHttpsServer.Response(429, "{\"error\":{\"code\":429}}")
                : CountingHttpsServer.Response.json("{\"places\":[{\"id\":\"p1\"}]}"), Duration.ofSeconds(5), cap);

        client.searchText("카페");

        assertThat(calls.get()).isEqualTo(2);
        verify(cap, times(2)).tryReserve();
    }

    @Test
    void 연결을_맺지_못한_오류만_다시_보낸다() {
        assertThat(GooglePlacesApiClientImpl.retryable(
                new ResourceAccessException("x", new ConnectException("refused")))).isTrue();
        assertThat(GooglePlacesApiClientImpl.retryable(
                new ResourceAccessException("x", new HttpConnectTimeoutException("connect timed out")))).isTrue();
        assertThat(GooglePlacesApiClientImpl.retryable(
                new ResourceAccessException("x", new HttpTimeoutException("request timed out")))).isFalse();
        assertThat(GooglePlacesApiClientImpl.retryable(
                new ResourceAccessException("x", new IOException("connection reset")))).isFalse();
    }
}

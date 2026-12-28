package com.trova.backend.geocoding;

import com.trova.backend.config.PooledHttpClient;
import com.trova.backend.support.CountingHttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 회귀(T85): 클라이언트 전송을 HttpURLConnection에서 JDK HttpClient로 바꿔도 보내는 요청(경로·쿼리·인증 헤더),
 * 응답 해석, 오류 상태 처리(429·5xx 재시도, 그 밖의 4xx 즉시 실패)가 그대로인지 로컬 HTTPS 시험 서버로 요청을 받아 고정한다.
 */
class KakaoLocalApiClientRequestTest {

    private CountingHttpsServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    private KakaoLocalApiClientImpl client(Function<CountingHttpsServer.Received, CountingHttpsServer.Response> handler)
            throws Exception {
        server = new CountingHttpsServer(handler, Duration.ZERO);
        return new KakaoLocalApiClientImpl("test-key", server.baseUrl(),
                PooledHttpClient.create(Duration.ofSeconds(3), CountingHttpsServer.clientSslContext()));
    }

    private KakaoLocalApiClientImpl client(String responseJson) throws Exception {
        return client(request -> CountingHttpsServer.Response.json(responseJson));
    }

    private static Map<String, String> params(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            params.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return params;
    }

    @Test
    void 키워드_검색은_인증_헤더와_검색어로_GET하고_문서를_읽는다() throws Exception {
        KakaoLocalApiClientImpl client = client("""
                {"meta":{"total_count":1},"documents":[{"place_name":"해운대 암소갈비집","x":"129.16","y":"35.16",
                "phone":"051-746-0033","address_name":"부산 해운대구 중동 1225-1","road_address_name":"부산 해운대구 중동2로10번길 32-10",
                "category_name":"음식점 > 한식","place_url":"http://place.map.kakao.com/1"}]}
                """);

        KakaoKeywordSearchResponse response = client.searchKeyword("해운대 암소갈비 & 밀면");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/v2/local/search/keyword.json");
        assertThat(params(request.query())).containsExactly(Map.entry("query", "해운대 암소갈비 & 밀면"));
        assertThat(request.authorization()).isEqualTo("KakaoAK test-key");
        assertThat(request.header("Content-Type")).isNull();
        assertThat(request.body()).isEmpty();

        KakaoKeywordSearchResponse.Document document = response.documents().get(0);
        assertThat(document.placeName()).isEqualTo("해운대 암소갈비집");
        assertThat(document.x()).isEqualTo("129.16");
        assertThat(document.y()).isEqualTo("35.16");
        assertThat(document.phone()).isEqualTo("051-746-0033");
        assertThat(document.addressName()).isEqualTo("부산 해운대구 중동 1225-1");
        assertThat(document.roadAddressName()).isEqualTo("부산 해운대구 중동2로10번길 32-10");
        assertThat(document.categoryName()).isEqualTo("음식점 > 한식");
        assertThat(document.placeUrl()).isEqualTo("http://place.map.kakao.com/1");
    }

    @Test
    void 주소_검색은_주소_경로로_보내고_도로명_주소를_읽는다() throws Exception {
        KakaoLocalApiClientImpl client = client("""
                {"documents":[{"address_name":"부산 해운대구 우동","x":"129.15","y":"35.16",
                "road_address":{"address_name":"부산 해운대구 해운대해변로 264"},"address_type":"REGION"}]}
                """);

        KakaoAddressSearchResponse response = client.searchAddress("부산 해운대구 우동");

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/v2/local/search/address.json");
        assertThat(params(request.query())).containsExactly(Map.entry("query", "부산 해운대구 우동"));
        assertThat(request.authorization()).isEqualTo("KakaoAK test-key");
        KakaoAddressSearchResponse.Document document = response.documents().get(0);
        assertThat(document.addressName()).isEqualTo("부산 해운대구 우동");
        assertThat(document.roadAddress().addressName()).isEqualTo("부산 해운대구 해운대해변로 264");
    }

    @Test
    void 근처_키워드_검색은_좌표_반경_거리순을_쿼리로_보낸다() throws Exception {
        KakaoLocalApiClientImpl client = client("{\"documents\":[]}");

        KakaoKeywordSearchResponse response = client.searchKeywordNear("카페", 129.16, 35.15, 500);

        CountingHttpsServer.Received request = server.received().get(0);
        assertThat(request.path()).isEqualTo("/v2/local/search/keyword.json");
        assertThat(params(request.query())).containsExactly(
                Map.entry("query", "카페"),
                Map.entry("x", "129.16"),
                Map.entry("y", "35.15"),
                Map.entry("radius", "500"),
                Map.entry("sort", "distance"));
        assertThat(response.documents()).isEmpty();
    }

    @Test
    void 서버가_gzip으로_압축한_응답도_풀어서_읽는다() throws Exception {
        KakaoLocalApiClientImpl client = client(request -> CountingHttpsServer.Response.gzipJson(
                "{\"documents\":[{\"place_name\":\"압축 응답\"}]}"));

        KakaoKeywordSearchResponse response = client.searchKeyword("카페");

        assertThat(response.documents().get(0).placeName()).isEqualTo("압축 응답");
    }

    @Test
    void 요청_한도_초과_429는_다시_시도해_성공한다() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        KakaoLocalApiClientImpl client = client(request -> calls.incrementAndGet() == 1
                ? new CountingHttpsServer.Response(429, "{}")
                : CountingHttpsServer.Response.json("{\"documents\":[{\"place_name\":\"카페\"}]}"));

        KakaoKeywordSearchResponse response = client.searchKeyword("카페");

        assertThat(server.received()).hasSize(2);
        assertThat(response.documents().get(0).placeName()).isEqualTo("카페");
    }

    @Test
    void 서버_오류가_세_번_계속되면_세_번_시도하고_서버_오류를_던진다() throws Exception {
        KakaoLocalApiClientImpl client = client(request -> new CountingHttpsServer.Response(500, "{}"));

        assertThatThrownBy(() -> client.searchAddress("부산"))
                .isInstanceOf(HttpServerErrorException.InternalServerError.class);
        assertThat(server.received()).hasSize(3);
    }

    @Test
    void 인증_오류_401은_다시_시도하지_않고_바로_던진다() throws Exception {
        KakaoLocalApiClientImpl client = client(request -> new CountingHttpsServer.Response(401,
                "{\"errorType\":\"AccessDeniedError\",\"message\":\"cannot find appkey\"}"));

        assertThatThrownBy(() -> client.searchKeyword("카페"))
                .isInstanceOf(HttpClientErrorException.Unauthorized.class)
                .hasMessageContaining("AccessDeniedError");
        assertThat(server.received()).hasSize(1);
    }
}

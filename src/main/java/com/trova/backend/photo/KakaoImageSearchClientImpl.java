package com.trova.backend.photo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

/**
 * 이미 쓰는 카카오 REST 키(app.kakao.rest-api-key)로 부른다. 재시도하지 않는다 — 실패하면 짧게 기록하고
 * 다음 조회 때 다시 본다(PlacePhotoService).
 */
@Component
public class KakaoImageSearchClientImpl implements KakaoImageSearchClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient restClient;

    public KakaoImageSearchClientImpl(@Value("${app.kakao.rest-api-key}") String restApiKey) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.restClient = RestClient.builder()
                .baseUrl("https://dapi.kakao.com")
                .defaultHeader("Authorization", "KakaoAK " + restApiKey)
                .requestFactory(requestFactory)
                .build();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Response(List<Document> documents) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Document(
            String collection,
            @JsonProperty("thumbnail_url") String thumbnailUrl,
            @JsonProperty("image_url") String imageUrl,
            Integer width,
            Integer height,
            @JsonProperty("display_sitename") String displaySitename,
            @JsonProperty("doc_url") String docUrl
    ) {
    }

    @Override
    public List<KakaoImage> search(String query, int size) {
        Response response = restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/v2/search/image")
                        .queryParam("query", query)
                        .queryParam("sort", "accuracy")
                        .queryParam("size", size)
                        .build())
                .retrieve()
                .body(Response.class);
        if (response == null || response.documents() == null) {
            return List.of();
        }
        return response.documents().stream()
                .map(d -> new KakaoImage(d.collection(), d.thumbnailUrl(), d.imageUrl(), d.width(), d.height(),
                        d.displaySitename(), d.docUrl()))
                .toList();
    }
}

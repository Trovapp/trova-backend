package com.trova.backend.photo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.trova.backend.shipandping.RequestIoTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

/**
 * 재시도하지 않는다 — 사진은 부가 정보라 실패하면 칸을 숨기면 되고, 사진 파일 요청을 다시 보내면 월 무료 한도만 줄어든다.
 */
@Component
public class GooglePlacePhotoClientImpl implements GooglePlacePhotoClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    // photos는 Place Details Essentials (IDs Only) 필드다 — 다른 필드를 더하면 그 필드의 등급으로 과금된다.
    static final String PHOTOS_FIELD_MASK = "photos";

    private final RestClient restClient;

    public GooglePlacePhotoClientImpl(@Value("${app.google.places-api-key}") String apiKey) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.restClient = RestClient.builder()
                .baseUrl("https://places.googleapis.com")
                .defaultHeader("X-Goog-Api-Key", apiKey)
                .requestFactory(requestFactory)
                .build();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PhotosResponse(List<Photo> photos) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Photo(String name, Integer widthPx, Integer heightPx, List<AuthorAttribution> authorAttributions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AuthorAttribution(String displayName, String uri) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record MediaResponse(String name, String photoUri) {
    }

    @Override
    public List<GooglePhotoRef> listPhotos(String googlePlaceId) {
        PhotosResponse response = RequestIoTime.googlePlacesCall(() -> restClient.get()
                .uri("/v1/places/{id}?languageCode=ko", googlePlaceId)
                .header("X-Goog-FieldMask", PHOTOS_FIELD_MASK)
                .retrieve()
                .body(PhotosResponse.class));
        if (response == null || response.photos() == null) {
            return List.of();
        }
        return response.photos().stream()
                .filter(p -> p.name() != null)
                .map(p -> new GooglePhotoRef(p.name(), p.widthPx(), p.heightPx(),
                        p.authorAttributions() == null ? List.of() : p.authorAttributions().stream()
                                .map(a -> new Author(a.displayName(), a.uri())).toList()))
                .toList();
    }

    @Override
    public String photoUri(String photoName, int maxWidthPx) {
        // photoName은 "places/{placeId}/photos/{ref}" — 슬래시를 그대로 경로에 둬야 해서 문자열로 잇는다(값은 구글 응답에서 온 것).
        MediaResponse response = RequestIoTime.googlePlacesCall(() -> restClient.get()
                .uri("/v1/" + photoName + "/media?maxWidthPx=" + maxWidthPx + "&skipHttpRedirect=true")
                .retrieve()
                .body(MediaResponse.class));
        return response == null ? null : response.photoUri();
    }
}

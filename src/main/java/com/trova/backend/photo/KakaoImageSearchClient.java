package com.trova.backend.photo;

import java.util.List;

/** 다음(카카오) 이미지 검색 /v2/search/image(T51). 응답에 제목이 없어 검색어를 정밀하게 만들어 부른다. */
public interface KakaoImageSearchClient {

    List<KakaoImage> search(String query, int size);

    record KakaoImage(
            String collection, String thumbnailUrl, String imageUrl, Integer width, Integer height,
            String displaySitename, String docUrl
    ) {
    }
}

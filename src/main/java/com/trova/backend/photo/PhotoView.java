package com.trova.backend.photo;

/**
 * 앱에 주는 사진 한 장(T51). source: GOOGLE | KAKAO.
 * 구글은 attribution(찍은 사람) 표시 필수, 카카오는 linkUrl(원본 글)·siteName(출처 사이트)을 크게 보기에서 보여 준다.
 */
public record PhotoView(
        String url, Integer width, Integer height, String source, Attribution attribution, String linkUrl, String siteName
) {
    public static final String GOOGLE = "GOOGLE";
    public static final String KAKAO = "KAKAO";

    public record Attribution(String name, String uri) {
    }
}

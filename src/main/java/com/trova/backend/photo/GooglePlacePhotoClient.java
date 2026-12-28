package com.trova.backend.photo;

import java.util.List;

/** 구글 장소 사진(T51). 키는 서버에만 있고, 앱에는 photoUri(키 없는 주소)만 넘긴다. */
public interface GooglePlacePhotoClient {

    /** 장소 상세에서 photos 필드만 요청한다(Place Details Essentials IDs Only — 무료·무제한). */
    List<GooglePhotoRef> listPhotos(String googlePlaceId);

    /** 사진 파일 요청(Place Details Photos SKU)을 skipHttpRedirect=true로 보내 photoUri만 받는다. */
    String photoUri(String photoName, int maxWidthPx);

    record GooglePhotoRef(String name, Integer widthPx, Integer heightPx, List<Author> authors) {
    }

    record Author(String displayName, String uri) {
    }
}

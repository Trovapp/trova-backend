package com.trova.backend.photo;

import java.util.Optional;

/** 후보 이미지를 앱처럼(Referer 없이) 받아 본다 — 받히면 앱에서도 뜨는 주소이고, 받은 바이트는 Gemini에 보낼 축소본이 된다. */
public interface ImageFetcher {

    /** 200 + image/* 이고 크기 상한 안이면 바이트, 아니면 빈 값(핫링크 차단·404·너무 큼 등). */
    Optional<byte[]> fetch(String url);
}

package com.trova.backend.photo;

import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gemini에 보내기 전에 규칙으로 후보를 줄인다(T51) — 출처·크기·비율·광고 단어·중복.
 * 카카오 이미지 검색은 제목을 주지 않아 내용은 Gemini가 보고, 여기서는 확실히 아닌 것만 뺀다.
 */
public final class PhotoCandidateRules {

    static final int MIN_WIDTH = 400;
    static final int MIN_HEIGHT = 300;
    // 가로/세로. 긴 배너(가로)와 긴 캡처·전단(세로)을 뺀다.
    static final double MAX_RATIO = 2.2;
    static final double MIN_RATIO = 0.45;
    static final int MAX_PER_DOC = 2;

    // 쇼핑·가격비교·중고거래·광고 출처 — 장소 사진이 아니라 상품·광고 이미지가 나온다.
    private static final List<String> BLOCKED_SOURCES = List.of(
            "shopping", "쇼핑", "coupang", "gmarket", "11st", "auction.co.kr", "smartstore", "danawa", "enuri",
            "aliexpress", "temu", "musinsa", "interpark", "yes24", "kyobobook", "aladin", "wemakeprice", "tmon",
            "bunjang", "daangn", "joongna", "ssg.com", "lotteon", "pinterest", "namu.wiki");

    private static final List<String> AD_WORDS = List.of(
            "banner", "logo", "coupon", "promotion", "promo", "/ad/", "_ad_", "ads.", "advert", "sponsor",
            "광고", "협찬", "이벤트", "할인", "쿠폰", "분양", "모집", "채용", "map.kakao", "staticmap", "/map/");

    private PhotoCandidateRules() {
    }

    public record Rejected(KakaoImage image, String reason) {
    }

    public record Result(List<KakaoImage> kept, List<Rejected> rejected) {
    }

    public static Result apply(List<KakaoImage> images) {
        List<KakaoImage> kept = new ArrayList<>();
        List<Rejected> rejected = new ArrayList<>();
        Set<String> seenImages = new HashSet<>();
        Map<String, Integer> perDoc = new HashMap<>();
        for (KakaoImage image : images) {
            String reason = reject(image);
            if (reason == null) {
                String imageKey = stripQuery(image.imageUrl());
                String thumbKey = image.thumbnailUrl() == null ? imageKey : image.thumbnailUrl();
                boolean newImage = seenImages.add(imageKey);
                boolean newThumb = seenImages.add("t:" + thumbKey);
                if (!newImage || !newThumb) {
                    reason = "중복";
                } else if (perDoc.merge(stripQuery(image.docUrl()), 1, Integer::sum) > MAX_PER_DOC) {
                    reason = "같은 글에서 이미 " + MAX_PER_DOC + "장";
                }
            }
            if (reason == null) {
                kept.add(image);
            } else {
                rejected.add(new Rejected(image, reason));
            }
        }
        return new Result(kept, rejected);
    }

    static String reject(KakaoImage image) {
        if (blank(image.imageUrl()) || blank(image.docUrl())) {
            return "주소 없음";
        }
        if (!image.imageUrl().startsWith("https://")) {
            return "https 아님";
        }
        if (image.width() == null || image.height() == null || image.width() <= 0 || image.height() <= 0) {
            return "크기 정보 없음";
        }
        if (image.width() < MIN_WIDTH || image.height() < MIN_HEIGHT) {
            return "작음(" + image.width() + "x" + image.height() + ")";
        }
        double ratio = (double) image.width() / image.height();
        if (ratio > MAX_RATIO || ratio < MIN_RATIO) {
            return "비율(" + image.width() + "x" + image.height() + ")";
        }
        String source = (nullToEmpty(image.displaySitename()) + " " + host(image.docUrl()) + " " + host(image.imageUrl()))
                .toLowerCase(Locale.ROOT);
        for (String blocked : BLOCKED_SOURCES) {
            if (source.contains(blocked)) {
                return "출처(" + blocked + ")";
            }
        }
        String text = (image.imageUrl() + " " + image.docUrl()).toLowerCase(Locale.ROOT);
        for (String word : AD_WORDS) {
            if (text.contains(word)) {
                return "광고 단어(" + word + ")";
            }
        }
        return null;
    }

    private static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String stripQuery(String url) {
        if (url == null) {
            return "";
        }
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}

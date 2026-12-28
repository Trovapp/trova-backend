package com.trova.backend.photo;

import java.util.List;

/**
 * 장소가 국내(대한민국)인지 판정한다 — 국내는 카카오 이미지 검색, 해외는 구글 사진(T51).
 * 주소를 먼저 본다. 주소로 정할 수 없을 때만 좌표를 본다. 좌표는 위경도 상자가 아니라 다각형으로 본다 —
 * 상자(위도 33~39, 경도 124~132)로는 후쿠오카·쓰시마·이키가 국내로 잡힌다.
 */
public final class KoreaRegion {

    private static final List<String> KOREA_MARKERS = List.of(
            "대한민국", "South Korea", "Republic of Korea", "Korea, Republic");

    // 국내 주소의 첫 토큰(시·도). "대한민국 "을 떼고 본다. 카카오 표기("서울", "경기")와 정식 표기를 모두 받는다.
    private static final List<String> SIDO_PREFIXES = List.of(
            "서울", "부산", "대구", "인천", "광주광역시", "광주 ", "대전", "울산", "세종",
            "경기", "강원", "충북", "충청", "충남", "전북", "전라", "전남", "경북", "경상", "경남", "제주");

    // 한국어·영어·현지어로 흔히 오는 해외 주소 표시. 국내 표시가 없고 이것이 있으면 해외로 본다.
    private static final List<String> FOREIGN_MARKERS = List.of(
            "일본", "Japan", "日本", "중국", "China", "中国", "대만", "Taiwan", "台灣", "台湾", "홍콩", "Hong Kong",
            "마카오", "Macau", "미국", "United States", "USA", "베트남", "Vietnam", "Việt Nam", "태국", "Thailand",
            "필리핀", "Philippines", "싱가포르", "Singapore", "말레이시아", "Malaysia", "인도네시아", "Indonesia",
            "프랑스", "France", "이탈리아", "Italy", "스페인", "Spain", "영국", "United Kingdom", "독일", "Germany",
            "호주", "Australia", "캐나다", "Canada", "러시아", "Russia", "몽골", "Mongolia", "괌", "Guam");

    /**
     * 위도·경도 꼭짓점(시계 방향). 백령도·울릉도·독도·제주·마라도를 넣고, 쓰시마(북단 34.70N 129.45E)·이키·규슈를 뺀다.
     * 북쪽 경계는 휴전선을 대강 따른다(북한 장소는 서비스 대상이 아니라 정밀하지 않아도 된다).
     */
    private static final double[][] POLYGON = {
            {38.10, 124.50}, {37.90, 126.70}, {38.30, 127.50}, {38.65, 128.35}, {38.00, 130.50},
            {37.70, 132.10}, {37.00, 132.10}, {36.00, 129.80}, {35.30, 129.50}, {35.00, 129.20},
            {34.75, 128.80}, {34.55, 128.50}, {34.00, 127.80}, {33.00, 127.00}, {32.95, 126.00},
            {33.30, 125.80}, {34.00, 124.90}, {35.50, 124.90}
    };

    private KoreaRegion() {
    }

    public static boolean isDomestic(String address, Double latitude, Double longitude) {
        Boolean byAddress = byAddress(address);
        if (byAddress != null) {
            return byAddress;
        }
        if (latitude == null || longitude == null) {
            return false;
        }
        return insidePolygon(latitude, longitude);
    }

    /**
     * 응답의 domestic 칸(예약 연결). isDomestic과 같은 규칙이지만 주소도 좌표도 없어 판정할 수 없으면 null이다.
     * isDomestic은 모르면 해외(false)로 보는데, 앱이 해외 업체를 잘못 띄우지 않게 모름을 따로 내려 준다.
     */
    public static Boolean domesticOrNull(String address, Double latitude, Double longitude) {
        Boolean byAddress = byAddress(address);
        if (byAddress != null) {
            return byAddress;
        }
        if (latitude == null || longitude == null) {
            return null;
        }
        return insidePolygon(latitude, longitude);
    }

    /** 주소로 정할 수 있으면 참·거짓, 아니면 null. */
    static Boolean byAddress(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        String trimmed = address.strip();
        for (String marker : KOREA_MARKERS) {
            if (trimmed.contains(marker)) {
                return true;
            }
        }
        // 시·도로 시작하는 국내 주소(카카오 표기)는 가게 이름에 나라 이름이 섞여도 국내다.
        String head = trimmed + " ";
        for (String sido : SIDO_PREFIXES) {
            if (head.startsWith(sido)) {
                return true;
            }
        }
        for (String marker : FOREIGN_MARKERS) {
            if (trimmed.contains(marker)) {
                return false;
            }
        }
        return null;
    }

    static boolean insidePolygon(double latitude, double longitude) {
        boolean inside = false;
        for (int i = 0, j = POLYGON.length - 1; i < POLYGON.length; j = i++) {
            double latI = POLYGON[i][0];
            double lngI = POLYGON[i][1];
            double latJ = POLYGON[j][0];
            double lngJ = POLYGON[j][1];
            boolean crosses = (latI > latitude) != (latJ > latitude);
            if (crosses && longitude < (lngJ - lngI) * (latitude - latI) / (latJ - latI) + lngI) {
                inside = !inside;
            }
        }
        return inside;
    }
}

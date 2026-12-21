package com.trova.backend.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;

/**
 * 예약 연결 업체 목록과 링크 틀(앱 기획 2026-12-21 예약 연결, 6.1 A안). 로그인 없이 읽고 하루 캐시한다.
 * 제휴 번호는 환경 변수에서 읽고 비어 있으면 null로 내려 일반 링크가 된다(제휴 번호는 주소에 그대로 보여 비밀값이 아니다).
 * 업체 순서는 국내·해외별 고정(정책 P4)이다. 앱은 종류·국내외로 거른 뒤 첫 업체를 대표 버튼, 나머지를 "다른 곳에서 찾기"에 쓴다.
 * 틀의 {q}는 지역과 장소 이름, {in}·{out}은 YYYY-MM-DD, {n}은 어른 수이며 값은 앱이 주소용으로 바꿔 넣는다.
 */
@RestController
public class BookingLinksController {

    static final int VERSION = 1;
    static final Duration CACHE = Duration.ofDays(1);

    public static final String LODGING = "LODGING";
    public static final String TOUR = "TOUR";
    public static final String RESTAURANT = "RESTAURANT";
    public static final String DOMESTIC = "DOMESTIC";
    public static final String OVERSEAS = "OVERSEAS";

    public record Provider(String id, String label, List<String> kinds, List<String> regions,
                           String template, String affiliateParam, String affiliateId) {
    }

    public record BookingLinksResponse(int version, List<Provider> providers) {
    }

    private final BookingLinksResponse response;

    public BookingLinksController(
            @Value("${app.booking.agoda-cid:}") String agodaCid,
            @Value("${app.booking.booking-aid:}") String bookingAid,
            @Value("${app.booking.klook-aid:}") String klookAid
    ) {
        this.response = new BookingLinksResponse(VERSION, List.of(
                // 국내 숙소 대표. 공개 제휴 프로그램이 없어 제휴 칸이 없다.
                new Provider("naver-hotels", "네이버 숙소", List.of(LODGING), List.of(DOMESTIC),
                        "https://hotels.naver.com/accommodation/search/{q}/domestic?checkIn={in}&checkOut={out}&adultCnt={n}",
                        null, null),
                // 해외 숙소 대표. 지역 이름으로 여는 검색 주소는 아직 가정이다(기획서 5.1).
                new Provider("agoda", "아고다", List.of(LODGING), List.of(OVERSEAS),
                        "https://www.agoda.com/search?textToSearch={q}&checkIn={in}&checkOut={out}&adults={n}",
                        "cid", blankToNull(agodaCid)),
                // 국내 숙소 "다른 곳에서 찾기", 해외 숙소 두 번째.
                new Provider("booking", "부킹닷컴", List.of(LODGING), List.of(DOMESTIC, OVERSEAS),
                        "https://www.booking.com/searchresults.html?ss={q}&checkin={in}&checkout={out}",
                        "aid", blankToNull(bookingAid)),
                // 마이리얼트립 제휴는 발급한 파트너 링크라 붙일 칸 이름을 확인하지 못했다. 확인 전에는 일반 링크만 낸다.
                new Provider("myrealtrip", "마이리얼트립", List.of(TOUR), List.of(DOMESTIC),
                        "https://www.myrealtrip.com/search?q={q}",
                        null, null),
                new Provider("klook", "클룩", List.of(TOUR), List.of(OVERSEAS),
                        "https://www.klook.com/ko/search/?query={q}",
                        "aid", blankToNull(klookAid)),
                new Provider("naver-map", "네이버 지도", List.of(RESTAURANT), List.of(DOMESTIC),
                        "https://map.naver.com/p/search/{q}",
                        null, null),
                new Provider("google-maps", "구글 지도", List.of(RESTAURANT), List.of(OVERSEAS),
                        "https://www.google.com/maps/search/?api=1&query={q}",
                        null, null)
        ));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    @GetMapping("/api/booking-links")
    public ResponseEntity<BookingLinksResponse> bookingLinks() {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(CACHE).cachePublic()).body(response);
    }
}

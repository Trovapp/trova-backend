package com.trova.backend.photo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class KoreaRegionTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "서울 시청, 37.5663, 126.9779",
            "부산 해운대, 35.1587, 129.1604",
            "부산 태종대, 35.0525, 129.0857",
            "거제 남단, 34.7300, 128.6200",
            "제주시, 33.4996, 126.5312",
            "서귀포 성산일출봉, 33.4581, 126.9426",
            "마라도, 33.1167, 126.2667",
            "독도, 37.2426, 131.8676",
            "울릉도, 37.4844, 130.9057",
            "백령도, 37.9666, 124.6694",
            "여수 거문도, 34.0300, 127.3100",
            "강원 고성, 38.3800, 128.4700"
    })
    void 주소_없이_좌표만_있으면_국내_다각형_안은_국내(String label, double lat, double lng) {
        assertThat(KoreaRegion.isDomestic(null, lat, lng)).as(label).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "후쿠오카 텐진, 33.5911, 130.3990",
            "쓰시마 이즈하라, 34.2030, 129.2878",
            "쓰시마 히타카쓰(북단), 34.6530, 129.4730",
            "이키섬, 33.7500, 129.6900",
            "시모노세키, 33.9578, 130.9414",
            "칭다오, 36.0671, 120.3826",
            "도쿄, 35.6762, 139.6503"
    })
    void 주소_없이_좌표만_있으면_한국_좌표_상자_안의_해외_지점도_해외(String label, double lat, double lng) {
        assertThat(KoreaRegion.isDomestic(null, lat, lng)).as(label).isFalse();
    }

    @Test
    void 단순_위경도_상자로는_후쿠오카와_쓰시마가_국내로_잡힌다_그래서_다각형을_쓴다() {
        // 상자(위도 33~39, 경도 124~132) 판정이었다면 아래 둘이 국내가 된다 — 다각형 판정이 이것을 막는지 함께 본다.
        assertThat(inNaiveBox(33.5911, 130.3990)).isTrue();
        assertThat(inNaiveBox(34.2030, 129.2878)).isTrue();
        assertThat(KoreaRegion.isDomestic(null, 33.5911, 130.3990)).isFalse();
        assertThat(KoreaRegion.isDomestic(null, 34.2030, 129.2878)).isFalse();
    }

    @Test
    void 주소가_대한민국이면_좌표와_상관없이_국내() {
        assertThat(KoreaRegion.isDomestic("대한민국 제주특별자치도 제주시 연동 123", null, null)).isTrue();
        assertThat(KoreaRegion.isDomestic("123 Sejong-daero, Jung-gu, Seoul, South Korea", 0.0, 0.0)).isTrue();
    }

    @Test
    void 카카오_표기_시도로_시작하는_주소는_국내() {
        assertThat(KoreaRegion.isDomestic("서울 마포구 연남동 223-14", null, null)).isTrue();
        assertThat(KoreaRegion.isDomestic("경북 울릉군 울릉읍 독도리", null, null)).isTrue();
        assertThat(KoreaRegion.isDomestic("제주특별자치도 서귀포시 대정읍 마라리", null, null)).isTrue();
        // 가게 이름에 나라 이름이 들어가도 시·도로 시작하면 국내다.
        assertThat(KoreaRegion.isDomestic("서울 용산구 이태원동 일본식라멘집", null, null)).isTrue();
    }

    @Test
    void 주소가_해외면_한국_좌표_상자_안이어도_해외() {
        assertThat(KoreaRegion.isDomestic("일본 후쿠오카현 후쿠오카시 주오구 텐진 2-1", 33.5911, 130.3990)).isFalse();
        assertThat(KoreaRegion.isDomestic("Izuhara, Tsushima, Nagasaki 817-0021 Japan", 34.2030, 129.2878)).isFalse();
        assertThat(KoreaRegion.isDomestic("日本、〒817-0021 長崎県対馬市厳原町", null, null)).isFalse();
    }

    @Test
    void 주소로_정할_수_없으면_좌표로_본다() {
        assertThat(KoreaRegion.isDomestic("Somewhere 12", 33.4996, 126.5312)).isTrue();
        assertThat(KoreaRegion.isDomestic("Somewhere 12", 34.2030, 129.2878)).isFalse();
    }

    @Test
    void 주소도_좌표도_없으면_해외로_본다() {
        assertThat(KoreaRegion.isDomestic(null, null, null)).isFalse();
        assertThat(KoreaRegion.isDomestic("  ", null, 126.9)).isFalse();
    }

    @Test
    void 예약_연결용_판정은_주소도_좌표도_없으면_null() {
        assertThat(KoreaRegion.domesticOrNull(null, null, null)).isNull();
        assertThat(KoreaRegion.domesticOrNull("Somewhere 12", null, null)).isNull();
        assertThat(KoreaRegion.domesticOrNull("제주특별자치도 제주시", null, null)).isTrue();
        assertThat(KoreaRegion.domesticOrNull("日本、〒817-0021 長崎県対馬市厳原町", null, null)).isFalse();
        assertThat(KoreaRegion.domesticOrNull(null, 33.4996, 126.5312)).isTrue();
        assertThat(KoreaRegion.domesticOrNull(null, 35.6762, 139.6503)).isFalse();
    }

    private static boolean inNaiveBox(double lat, double lng) {
        return lat >= 33 && lat <= 39 && lng >= 124 && lng <= 132;
    }
}

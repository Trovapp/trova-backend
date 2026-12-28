package com.trova.backend.geocoding;

import com.trova.backend.service.ApiCallLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
@ExtendWith(MockitoExtension.class)
class KakaoGeocodingServiceTest {

    @Mock
    private KakaoLocalApiClient kakaoLocalApiClient;

    @Mock
    private ApiCallLogService apiCallLogService;

    @InjectMocks
    private KakaoGeocodingService kakaoGeocodingService;

    @Test
    void 검색_결과가_있으면_좌표와_상세정보를_함께_반환한다() {
        when(kakaoLocalApiClient.searchKeyword("부산 해운대")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "해운대해수욕장", "129.160384", "35.158698", "051-749-4062",
                                "부산 해운대구 우동", "부산 해운대구 해운대해변로 264", "관광,명소 > 해수욕장",
                                "http://place.map.kakao.com/8achiudz")
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("해운대"), "부산", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(35.158698);
        assertThat(result.longitude()).isEqualTo(129.160384);
        assertThat(result.matchedName()).isEqualTo("해운대해수욕장");
        assertThat(result.phone()).isEqualTo("051-749-4062");
        assertThat(result.address()).isEqualTo("부산 해운대구 우동");
        assertThat(result.roadAddress()).isEqualTo("부산 해운대구 해운대해변로 264");
        assertThat(result.kakaoCategoryName()).isEqualTo("관광,명소 > 해수욕장");
        assertThat(result.kakaoPlaceUrl()).isEqualTo("http://place.map.kakao.com/8achiudz");
    }

    @Test
    void 정확_매칭과_region_폴백_둘_다_없으면_빈_결과를_반환한다() {
        when(kakaoLocalApiClient.searchKeyword("어딘가 없는곳")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("어딘가")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("없는곳"), "어딘가", Set.of(), 1L);

        assertThat(result.latitude()).isNull();
        assertThat(result.longitude()).isNull();
        assertThat(result.matchedName()).isNull();
    }

    @Test
    void 정확_매칭에_실패하면_region만으로_재검색해서_좌표만_반환하고_상세정보는_채우지_않는다() {
        when(kakaoLocalApiClient.searchKeyword("부산 광알리")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("부산")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "부산광역시", "129.075642", "35.179554", "051-000-0000",
                                "부산 연제구", "부산 연제구 중앙대로", "지역시설 > 관공서", "http://place.map.kakao.com/x")
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("광알리"), "부산", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(35.179554);
        assertThat(result.longitude()).isEqualTo(129.075642);
        assertThat(result.matchedName()).isNull();
        assertThat(result.phone()).isNull();
        assertThat(result.address()).isNull();
        assertThat(result.roadAddress()).isNull();
        assertThat(result.kakaoCategoryName()).isNull();
        assertThat(result.kakaoPlaceUrl()).isNull();
    }

    @Test
    void region이_없으면_폴백_없이_한_번만_검색한다() {
        when(kakaoLocalApiClient.searchKeyword("없는곳")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("없는곳"), null, Set.of(), 1L);

        assertThat(result.latitude()).isNull();
        assertThat(result.longitude()).isNull();
    }

    @Test
    void 클라이언트가_예외를_던지면_region_폴백을_시도한다() {
        when(kakaoLocalApiClient.searchKeyword("장애 지역"))
                .thenThrow(new RuntimeException("카카오 API 오류"));
        when(kakaoLocalApiClient.searchKeyword("장애")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "장애", "127.0", "37.0", null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("지역"), "장애", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(37.0);
        assertThat(result.longitude()).isEqualTo(127.0);
    }

    @Test
    void 첫_번째_후보가_실패해도_두_번째_후보로_매칭되면_확인된_이름을_반환한다() {
        when(kakaoLocalApiClient.searchKeyword("인천 하늘기")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("인천 하늘길")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "하늘길", "126.7", "37.4", null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("하늘기", "하늘길"), "인천", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(37.4);
        assertThat(result.longitude()).isEqualTo(126.7);
        assertThat(result.matchedName()).isEqualTo("하늘길");
    }

    @Test
    void 모든_후보가_실패하면_region만으로_재검색한다() {
        when(kakaoLocalApiClient.searchKeyword("인천 하늘기")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("인천 하늘길")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("인천")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "인천광역시", "126.7", "37.45", null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("하늘기", "하늘길"), "인천", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(37.45);
        assertThat(result.longitude()).isEqualTo(126.7);
        assertThat(result.matchedName()).isNull();
    }

    @Test
    void region_폴백_결과가_이미_사용된_좌표와_겹치면_좌표_없이_반환한다() {
        // "청연로"는 전주에 없는 도로명이라 후보 검색이 전부 실패하고, region("전주") 폴백
        // 검색의 1등 결과가 하필 이 영상에서 이미 확정된 다른 장소("전주한옥마을")와 좌표가
        // 완전히 겹치는 실제 사례를 재현한다 — 이 경우 좌표를 채택하지 말고 비워야 한다.
        when(kakaoLocalApiClient.searchKeyword("전주 청연로")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("전주")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "전주한옥마을", "127.152557001422", "35.814777443298",
                                null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(
                List.of("청연로"), "전주", Set.of("35.814777443298,127.152557001422"), 1L);

        assertThat(result.latitude()).isNull();
        assertThat(result.longitude()).isNull();
        assertThat(result.matchedName()).isNull();
    }

    @Test
    void region_폴백_결과가_겹치지_않으면_평소처럼_좌표만_반환한다() {
        when(kakaoLocalApiClient.searchKeyword("부산 광알리")).thenReturn(
                new KakaoKeywordSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("부산")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "부산광역시", "129.075642", "35.179554",
                                null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(
                List.of("광알리"), "부산", Set.of("37.0,127.0"), 1L);

        assertThat(result.latitude()).isEqualTo(35.179554);
        assertThat(result.longitude()).isEqualTo(129.075642);
    }

    @Test
    void 검색_결과가_여러_개면_1등_외_나머지가_대안_후보로_담긴다() {
        when(kakaoLocalApiClient.searchKeyword("서울 스타벅스")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "스타벅스 강남점", "127.0", "37.5", null, null, null, null, null),
                        new KakaoKeywordSearchResponse.Document(
                                "스타벅스 홍대점", "126.9", "37.55", null, null, null, null, null),
                        new KakaoKeywordSearchResponse.Document(
                                "스타벅스 잠실점", "127.1", "37.51", null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("스타벅스"), "서울", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("스타벅스 강남점");
        assertThat(result.alternativeCandidates()).hasSize(2);
        assertThat(result.alternativeCandidates().get(0).placeName()).isEqualTo("스타벅스 홍대점");
        assertThat(result.alternativeCandidates().get(1).placeName()).isEqualTo("스타벅스 잠실점");
    }

    @Test
    void 검색_결과가_하나뿐이면_대안_후보가_비어있다() {
        when(kakaoLocalApiClient.searchKeyword("부산 해운대")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(
                        new KakaoKeywordSearchResponse.Document(
                                "해운대해수욕장", "129.160384", "35.158698", null, null, null, null, null)
                )));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("해운대"), "부산", Set.of(), 1L);

        assertThat(result.alternativeCandidates()).isEmpty();
    }

    // ---- 이름 비교(#625) — 카카오 키워드 검색은 없는 가게도 비슷한 다른 가게를 1등으로 돌려준다 ----

    private static KakaoKeywordSearchResponse.Document doc(String name, String x, String y) {
        return new KakaoKeywordSearchResponse.Document(name, x, y, null, null, null, null, null);
    }

    @Test
    void 카카오_1등_이름이_다르고_아래_순위에_같은_이름이_있으면_그것을_고른다() {
        // 앱 실측 45번: "목포 구름토스트" 검색 1등이 이삭토스트 목포신흥점이었다.
        when(kakaoLocalApiClient.searchKeyword("목포 구름토스트")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("이삭토스트 목포신흥점", "126.40", "34.80"),
                doc("에그드랍 목포점", "126.41", "34.81"),
                doc("구름토스트 본점", "126.38", "34.79"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("구름토스트"), "목포", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("구름토스트 본점");
        assertThat(result.latitude()).isEqualTo(34.79);
        // 재검토가 원래 1등과 비교할 수 있게 나머지는 원래 순서대로 대안 후보로 남긴다.
        assertThat(result.alternativeCandidates()).extracting(KakaoKeywordSearchResponse.Document::placeName)
                .containsExactly("이삭토스트 목포신흥점", "에그드랍 목포점");
    }

    @Test
    void 어느_결과도_이름이_맞지_않으면_지금처럼_1등을_쓴다() {
        when(kakaoLocalApiClient.searchKeyword("울산 수형당")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("금빵", "129.30", "35.55"),
                doc("빵굽는집", "129.31", "35.56"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("수형당"), "울산", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("금빵");
        assertThat(result.alternativeCandidates()).extracting(KakaoKeywordSearchResponse.Document::placeName)
                .containsExactly("빵굽는집");
    }

    @Test
    void 첫_이름_후보의_결과가_모두_다른_가게면_다음_이름_후보에서_맞는_것을_쓴다() {
        when(kakaoLocalApiClient.searchKeyword("제주 하늘기")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("기념품샵 바다", "126.5", "33.4"))));
        when(kakaoLocalApiClient.searchKeyword("제주 하늘길")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("하늘길 카페", "126.6", "33.5"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("하늘기", "하늘길"), "제주", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("하늘길 카페");
    }

    @Test
    void 이름_비교는_띄어쓰기와_지점명과_괄호를_무시한다() {
        when(kakaoLocalApiClient.searchKeyword("양평 두물머리 연핫도그")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("두물머리 주차장", "127.31", "37.53"),
                doc("연핫도그(두물머리점)", "127.32", "37.54"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("두물머리 연핫도그"), "양평", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("연핫도그(두물머리점)");
    }

    @Test
    void 아래_순위_이름이_검색_이름의_일부일_뿐이면_1등을_유지한다() {
        // PR #626 검토 반례: "망원시장 고로케"의 아래 순위 "망원시장"은 검색 이름에 포함될 뿐 같은 곳이 아니다.
        when(kakaoLocalApiClient.searchKeyword("서울 망원시장 고로케")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("바삭고로케 망원점", "126.90", "37.55"),
                doc("망원시장", "126.91", "37.56"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("망원시장 고로케"), "서울", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("바삭고로케 망원점");
        assertThat(result.alternativeCandidates()).extracting(KakaoKeywordSearchResponse.Document::placeName)
                .containsExactly("망원시장");
    }

    @Test
    void 카카오_표기가_지점명을_붙인_같은_가게면_1등을_그대로_쓴다() {
        when(kakaoLocalApiClient.searchKeyword("제주 시소카이막")).thenReturn(new KakaoKeywordSearchResponse(List.of(
                doc("시소카이막 애월점", "126.3", "33.4"),
                doc("시소 애월", "126.31", "33.41"))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("시소카이막"), "제주", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("시소카이막 애월점");
    }

    // ---- 주소로 좌표 찾기(#61) ----

    private static KakaoAddressSearchResponse addressAt(String x, String y) {
        return new KakaoAddressSearchResponse(List.of(new KakaoAddressSearchResponse.Document(
                "부산 해운대구 우동 629-16", x, y,
                new KakaoAddressSearchResponse.RoadAddress("부산 해운대구 우동1로 45"))));
    }

    @Test
    void 주소가_있으면_주소_좌표_근처에서_이름으로_찾은_장소를_쓴다() {
        when(kakaoLocalApiClient.searchAddress("부산 해운대구 우동1로 45")).thenReturn(addressAt("129.1601", "35.1631"));
        when(kakaoLocalApiClient.searchKeywordNear("요미우돈교자", 129.1601, 35.1631, KakaoGeocodingService.ADDRESS_NEARBY_RADIUS_METERS))
                .thenReturn(new KakaoKeywordSearchResponse(List.of(new KakaoKeywordSearchResponse.Document(
                        "요미우돈교자 해운대점", "129.1602", "35.1632", "051-000-0000",
                        "부산 해운대구 우동 629-16", "부산 해운대구 우동1로 45", "음식점 > 일식 > 우동",
                        "http://place.map.kakao.com/1"))));

        GeocodingResult result = kakaoGeocodingService.geocode(
                List.of("요미우돈교자"), "부산", "부산 해운대구 우동1로 45", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("요미우돈교자 해운대점");
        assertThat(result.latitude()).isEqualTo(35.1632);
        assertThat(result.phone()).isEqualTo("051-000-0000");
        verify(kakaoLocalApiClient, never()).searchKeyword(any());
    }

    @Test
    void 주소_근처에서_이름을_못_찾으면_주소_좌표를_그대로_쓴다() {
        // 지역 중심 좌표(region 폴백)보다 작성자가 적은 주소의 좌표가 훨씬 정확하다.
        when(kakaoLocalApiClient.searchAddress("부산 해운대구 우동1로 45")).thenReturn(addressAt("129.1601", "35.1631"));
        when(kakaoLocalApiClient.searchKeywordNear(any(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(new KakaoKeywordSearchResponse(List.of()));

        GeocodingResult result = kakaoGeocodingService.geocode(
                List.of("요미우돈교자"), "부산", "부산 해운대구 우동1로 45", Set.of(), 1L);

        assertThat(result.latitude()).isEqualTo(35.1631);
        assertThat(result.longitude()).isEqualTo(129.1601);
        assertThat(result.matchedName()).isNull();
        assertThat(result.roadAddress()).isEqualTo("부산 해운대구 우동1로 45");
        verify(kakaoLocalApiClient, never()).searchKeyword(any());
    }

    @Test
    void 주소_검색이_실패하면_기존처럼_이름으로_찾는다() {
        when(kakaoLocalApiClient.searchAddress("지어낸 주소")).thenReturn(new KakaoAddressSearchResponse(List.of()));
        when(kakaoLocalApiClient.searchKeyword("부산 해운대")).thenReturn(
                new KakaoKeywordSearchResponse(List.of(new KakaoKeywordSearchResponse.Document(
                        "해운대해수욕장", "129.160384", "35.158698", null, null, null, null, null))));

        GeocodingResult result = kakaoGeocodingService.geocode(List.of("해운대"), "부산", "지어낸 주소", Set.of(), 1L);

        assertThat(result.matchedName()).isEqualTo("해운대해수욕장");
    }
}

package com.trova.backend.controller;

import com.trova.backend.controller.PlacesController.PlaceResponse;
import com.trova.backend.entity.SourcePlatform;
import com.trova.backend.repository.SavedPlaceListRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** 영상 장소 응답의 domestic(예약 연결 업체 고르기). photo/KoreaRegion 판정을 쓰고, 모르면 null이다. */
class PlaceResponseDomesticTest {

    private static SavedPlaceListRow row(String address, String roadAddress, Double lat, Double lng) {
        return new SavedPlaceListRow(1L, 2L, "https://youtu.be/x", "장소", null, null, lat, lng,
                "https://youtu.be/x", "제목", SourcePlatform.YOUTUBE, LocalDateTime.of(2026, 12, 21, 10, 0),
                null, null, null, address, roadAddress, null, null, null, null);
    }

    @Test
    void 주소가_국내면_true_해외면_false다() {
        assertThat(PlaceResponse.from(row("제주특별자치도 제주시 애월읍", null, null, null)).domestic()).isTrue();
        assertThat(PlaceResponse.from(row(null, "서울 마포구 양화로 1", null, null)).domestic()).isTrue();
        assertThat(PlaceResponse.from(row("日本、大阪府大阪市中央区", null, 34.68, 135.52)).domestic()).isFalse();
    }

    @Test
    void 주소가_없으면_좌표로_보고_둘_다_없으면_null이다() {
        assertThat(PlaceResponse.from(row(null, null, 33.4996, 126.5312)).domestic()).isTrue();
        assertThat(PlaceResponse.from(row(null, null, 35.6762, 139.6503)).domestic()).isFalse();
        assertThat(PlaceResponse.from(row(null, null, null, null)).domestic()).isNull();
    }
}

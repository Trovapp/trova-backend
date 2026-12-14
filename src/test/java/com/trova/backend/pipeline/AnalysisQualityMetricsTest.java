package com.trova.backend.pipeline;

import com.trova.backend.geocoding.GeocodingResult;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnalysisQualityMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AnalysisQualityMetrics metrics = new AnalysisQualityMetrics(registry);

    @Test
    void 주소로_플랫폼을_나눈다() {
        assertThat(AnalysisQualityMetrics.platform("https://youtu.be/abc")).isEqualTo(AnalysisQualityMetrics.Platform.YOUTUBE);
        assertThat(AnalysisQualityMetrics.platform("https://www.youtube.com/shorts/abc"))
                .isEqualTo(AnalysisQualityMetrics.Platform.YOUTUBE);
        assertThat(AnalysisQualityMetrics.platform("https://www.instagram.com/reel/abc/"))
                .isEqualTo(AnalysisQualityMetrics.Platform.INSTAGRAM);
        assertThat(AnalysisQualityMetrics.platform("https://tiktok.com/@a/video/1")).isEqualTo(AnalysisQualityMetrics.Platform.OTHER);
        assertThat(AnalysisQualityMetrics.platform(null)).isEqualTo(AnalysisQualityMetrics.Platform.OTHER);
    }

    @Test
    void 장소_0곳은_1차_후보_수로_후보_없음과_모두_빠짐을_나눈다() {
        assertThat(AnalysisQualityMetrics.zeroOutcome(0)).isEqualTo(AnalysisQualityMetrics.Outcome.ZERO_NO_CANDIDATE);
        assertThat(AnalysisQualityMetrics.zeroOutcome(3)).isEqualTo(AnalysisQualityMetrics.Outcome.ZERO_ALL_DROPPED);
        // 후보 수를 싣지 않는 예전 스크립트 출력 — 나눌 근거가 없어 후보 없음으로 둔다(같은 배포에서는 생기지 않음).
        assertThat(AnalysisQualityMetrics.zeroOutcome(null)).isEqualTo(AnalysisQualityMetrics.Outcome.ZERO_NO_CANDIDATE);
    }

    @Test
    void 실패를_사유별로_나눈다() {
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): NOT_PLACE_CONTENT 장소를 소개하는 콘텐츠가 아님 (후보 2개)")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.ZERO_NOT_TRAVEL);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 시간 초과: x", PipelineException.Source.TIMEOUT)))
                .isEqualTo(AnalysisQualityMetrics.Outcome.TIMEOUT);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): GEMINI_DAILY_QUOTA_EXCEEDED Gemini 하루 한도 소진")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.GEMINI_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): }", PipelineException.Source.GEMINI)))
                .isEqualTo(AnalysisQualityMetrics.Outcome.GEMINI_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): SOURCE_RATE_LIMITED 인스타그램이 요청을 막음(429)")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.DOWNLOAD_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): SOURCE_UNAVAILABLE 볼 수 없는 영상(private)")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.DOWNLOAD_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): NO_MEDIA 게시물에서 영상도 사진도 받지 못했습니다")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.DOWNLOAD_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): ERROR: Sign in", PipelineException.Source.DOWNLOAD)))
                .isEqualTo(AnalysisQualityMetrics.Outcome.DOWNLOAD_FAILED);
        assertThat(outcomeOf(new PipelineException("파이프라인 실행 실패(exit=1): KeyError: 'x'")))
                .isEqualTo(AnalysisQualityMetrics.Outcome.ERROR);
        assertThat(outcomeOf(new IllegalStateException())).isEqualTo(AnalysisQualityMetrics.Outcome.ERROR);
    }

    private static AnalysisQualityMetrics.Outcome outcomeOf(Exception e) {
        return AnalysisQualityMetrics.failureOutcome(e);
    }

    @Test
    void 카카오_이름이_어느_후보와도_정규화_후_포함_관계가_아니면_불일치다() {
        // "목포 구름토스트"를 찾았는데 카카오 1등이 이삭토스트 목포신흥점이었다(#625).
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("목포 구름토스트"), "이삭토스트 목포신흥점")).isTrue();
        // 띄어쓰기·기호·대소문자·괄호·지점 단어를 빼고 포함 관계면 같은 곳이다.
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("해운대 암소갈비"), "해운대암소갈비집")).isFalse();
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("CAFE KNOTTED"), "카페 노티드(cafe knotted) 청담점")).isTrue();
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("Cafe-Knotted"), "cafe knotted")).isFalse();
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("연핫도그"), "연핫도그 (두물머리점)")).isFalse();
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("스타벅스"), "스타벅스 강남R점")).isFalse();
        // 지점이 달라도 상호가 같으면 이름 불일치가 아니다(다른 지점 표시는 근처 지점 찾기가 따로 한다, #414).
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("이삭토스트 홍대점"), "이삭토스트 서울명동성당점")).isFalse();
        // 후보 중 하나라도 맞으면 불일치가 아니다.
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("구름 토스트", "이삭토스트"), "이삭토스트 목포신흥점")).isFalse();
        // "토스트"처럼 일반명사뿐인 짧은 이름은 포함돼도 같다고 보지 않는다.
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("토스트"), "이삭토스트 목포신흥점")).isTrue();
        // 카카오 이름이 없으면(지역 중심·주소 좌표) 비교하지 않는다.
        assertThat(AnalysisQualityMetrics.nameMismatch(List.of("구름토스트"), null)).isFalse();
    }

    @Test
    void 이름_불일치는_카카오_이름이_있는_결과만_센다() {
        List<ExtractedPlace> extracted = List.of(
                new ExtractedPlace("목포 구름토스트", "목포", "restaurant", 0.9, null, null, null),
                new ExtractedPlace("해운대", "부산", "attraction", 0.9, null, null, null),
                new ExtractedPlace("어딘가", "부산", "attraction", 0.9, null, null, null));
        List<GeocodingResult> geocoded = List.of(
                new GeocodingResult(34.8, 126.4, "이삭토스트 목포신흥점", null, null, null, null, null, null),
                new GeocodingResult(35.1, 129.1, "해운대해수욕장", null, null, null, null, null, null),
                GeocodingResult.coordinatesOnly(35.1, 129.0));

        assertThat(AnalysisQualityMetrics.countNameMismatches(extracted, geocoded)).isEqualTo(1);
        assertThat(AnalysisQualityMetrics.countNameMismatches(extracted, List.of())).isZero();
    }

    @Test
    void 분석_한_건의_결과와_장소_수와_빠진_후보_수를_남긴다() {
        metrics.record(7L, AnalysisQualityMetrics.Platform.YOUTUBE, AnalysisQualityMetrics.Outcome.PLACES, 3, 5, 1);

        assertThat(registry.get("trova.analysis.result").tags("platform", "youtube", "outcome", "places").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("trova.analysis.places").tag("platform", "youtube").summary().totalAmount()).isEqualTo(3.0);
        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "youtube").summary().totalAmount())
                .isEqualTo(2.0);
        assertThat(registry.get("trova.geocode.name_mismatch").tag("platform", "youtube").counter().count()).isEqualTo(1.0);
    }

    @Test
    void 장소_0곳은_장소_수_0으로_남기고_실패는_장소_수를_남기지_않는다() {
        metrics.record(1L, AnalysisQualityMetrics.Platform.INSTAGRAM, AnalysisQualityMetrics.Outcome.ZERO_ALL_DROPPED, null, 4, 0);
        metrics.record(2L, AnalysisQualityMetrics.Platform.INSTAGRAM, AnalysisQualityMetrics.Outcome.ZERO_NOT_TRAVEL, null, null, 0);
        metrics.record(3L, AnalysisQualityMetrics.Platform.INSTAGRAM, AnalysisQualityMetrics.Outcome.TIMEOUT, null, null, 0);

        assertThat(registry.get("trova.analysis.places").tag("platform", "instagram").summary().count()).isEqualTo(2);
        assertThat(registry.get("trova.analysis.places").tag("platform", "instagram").summary().totalAmount()).isZero();
        // 후보 수를 아는 건만 뺀다.
        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "instagram").summary().count()).isEqualTo(1);
        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "instagram").summary().totalAmount())
                .isEqualTo(4.0);
        assertThat(registry.get("trova.analysis.result").tags("platform", "instagram", "outcome", "timeout").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void 이차가_후보보다_많이_내면_빠진_수를_남기지_않는다() {
        metrics.record(1L, AnalysisQualityMetrics.Platform.OTHER, AnalysisQualityMetrics.Outcome.PLACES, 4, 2, 0);

        assertThat(registry.get("trova.analysis.candidates.dropped").tag("platform", "other").summary().count()).isZero();
    }

    @Test
    void 영상별로_맞춰_볼_로그_한_줄은_값만_담는다() {
        assertThat(AnalysisQualityMetrics.logLine(AnalysisQualityMetrics.Platform.YOUTUBE,
                AnalysisQualityMetrics.Outcome.PLACES, 3, 5, 1))
                .isEqualTo("platform=youtube outcome=places places=3 candidates=5 dropped=2 nameMismatch=1");
        assertThat(AnalysisQualityMetrics.logLine(AnalysisQualityMetrics.Platform.INSTAGRAM,
                AnalysisQualityMetrics.Outcome.TIMEOUT, null, null, 0))
                .isEqualTo("platform=instagram outcome=timeout places=- candidates=- dropped=- nameMismatch=0");
    }

    @Test
    void 첫_분석_전에도_모든_라벨_조합이_0으로_보인다() {
        assertThat(registry.find("trova.analysis.result").counters()).hasSize(3 * 8);
        assertThat(registry.find("trova.analysis.places").summaries()).hasSize(3);
        assertThat(registry.find("trova.analysis.candidates.dropped").summaries()).hasSize(3);
        assertThat(registry.find("trova.geocode.name_mismatch").counters()).hasSize(3);
        assertThat(registry.get("trova.analysis.result").tags("platform", "other", "outcome", "download_failed").counter().count())
                .isZero();
    }

    @Test
    void 지표_기록이_실패해도_분석에_예외를_던지지_않는다() {
        MeterRegistry broken = mock(MeterRegistry.class);
        when(broken.config()).thenThrow(new IllegalStateException("registry closed"));

        assertThatCode(() -> new AnalysisQualityMetrics(broken).record(1L, AnalysisQualityMetrics.Platform.YOUTUBE,
                AnalysisQualityMetrics.Outcome.PLACES, 1, 1, 0)).doesNotThrowAnyException();
    }
}

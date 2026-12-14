package com.trova.backend.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PipelineOutputParserTest {

    @Test
    void 정상_출력을_파싱한다() {
        String stdout = """
                {
                  "title": "부산 여행 브이로그",
                  "places": [
                    {"name": "해운대", "region": "부산", "category": "attraction", "confidence": 0.95},
                    {"name": "송정 씨앗호떡", "region": null, "category": "restaurant", "confidence": 0.8}
                  ]
                }
                """;

        PipelineOutput output = PipelineOutputParser.parse(stdout);

        assertThat(output.title()).isEqualTo("부산 여행 브이로그");
        List<ExtractedPlace> places = output.places();
        assertThat(places).hasSize(2);
        assertThat(places.get(0).name()).isEqualTo("해운대");
        assertThat(places.get(0).region()).isEqualTo("부산");
        assertThat(places.get(0).category()).isEqualTo("attraction");
        assertThat(places.get(0).confidence()).isEqualTo(0.95);
        assertThat(places.get(1).region()).isNull();
    }

    @Test
    void 영상에서_말한_내용을_함께_파싱하고_없으면_빈_목록으로_둔다() {
        // #104: 장소마다 영상이 말한 추천 메뉴·웨이팅 같은 정보를 함께 받는다.
        String stdout = """
                {
                  "title": "해운대 맛집",
                  "places": [
                    {"name": "크림우동집", "region": "부산", "category": "restaurant", "confidence": 0.9,
                     "videoNotes": ["추천 메뉴: 명란 크림우동", "웨이팅 30분"]},
                    {"name": "해운대", "region": "부산", "category": "attraction", "confidence": 0.95}
                  ]
                }
                """;

        List<ExtractedPlace> places = PipelineOutputParser.parse(stdout).places();

        assertThat(places.get(0).videoNotes()).containsExactly("추천 메뉴: 명란 크림우동", "웨이팅 30분");
        assertThat(places.get(1).videoNotes()).isEmpty();
    }

    @Test
    void title이_null이어도_places는_정상_파싱된다() {
        String stdout = """
                {
                  "title": null,
                  "places": [
                    {"name": "장소", "region": null, "category": "cafe", "confidence": 0.9}
                  ]
                }
                """;

        PipelineOutput output = PipelineOutputParser.parse(stdout);

        assertThat(output.title()).isNull();
        assertThat(output.places()).hasSize(1);
    }

    @Test
    void 빈_places_배열은_빈_리스트를_반환한다() {
        PipelineOutput output = PipelineOutputParser.parse("""
                {"title": "제목", "places": []}
                """);

        assertThat(output.title()).isEqualTo("제목");
        assertThat(output.places()).isEmpty();
    }

    @Test
    void 예상하지_못한_필드가_있어도_무시하고_파싱한다() {
        String stdout = """
                {
                  "title": "제목",
                  "places": [
                    {"name": "장소", "region": null, "category": "cafe", "confidence": 0.9, "evidence": "화면 자막"}
                  ],
                  "extra": "무시됨"
                }
                """;

        PipelineOutput output = PipelineOutputParser.parse(stdout);

        assertThat(output.places()).hasSize(1);
        assertThat(output.places().get(0).name()).isEqualTo("장소");
    }

    @Test
    void 잘못된_JSON이면_예외를_던진다() {
        org.junit.jupiter.api.Assertions.assertThrows(
                PipelineException.class,
                () -> PipelineOutputParser.parse("이건 JSON이 아님"));
    }

    @Test
    void dayNumber와_orderInDay가_있으면_함께_파싱된다() {
        String stdout = """
                {
                  "title": "일정 영상",
                  "places": [
                    {"name": "해운대", "region": "부산", "category": "attraction", "confidence": 0.95, "dayNumber": 1, "orderInDay": 1},
                    {"name": "서면", "region": "부산", "category": "shopping", "confidence": 0.9, "dayNumber": 2, "orderInDay": 1}
                  ]
                }
                """;

        List<ExtractedPlace> places = PipelineOutputParser.parse(stdout).places();

        assertThat(places.get(0).dayNumber()).isEqualTo(1);
        assertThat(places.get(0).orderInDay()).isEqualTo(1);
        assertThat(places.get(1).dayNumber()).isEqualTo(2);
    }

    @Test
    void nameCandidates가_있으면_함께_파싱된다() {
        String stdout = """
                {
                  "title": "인천 여행",
                  "places": [
                    {"name": "하늘기", "region": "인천", "category": "attraction", "confidence": 0.6, "nameCandidates": ["하늘기", "하늘길"]}
                  ]
                }
                """;

        List<ExtractedPlace> places = PipelineOutputParser.parse(stdout).places();

        assertThat(places.get(0).nameCandidates()).containsExactly("하늘기", "하늘길");
    }

    @Test
    void nameCandidates가_없으면_name_하나로_기본값이_채워진다() {
        String stdout = """
                {
                  "title": "인천 여행",
                  "places": [
                    {"name": "청라역", "region": "인천", "category": "attraction", "confidence": 0.95}
                  ]
                }
                """;

        List<ExtractedPlace> places = PipelineOutputParser.parse(stdout).places();

        assertThat(places.get(0).nameCandidates()).containsExactly("청라역");
    }

    @Test
    void dayNumber와_orderInDay가_없으면_null로_파싱된다() {
        String stdout = """
                {
                  "title": "일반 영상",
                  "places": [
                    {"name": "해운대", "region": "부산", "category": "attraction", "confidence": 0.95}
                  ]
                }
                """;

        List<ExtractedPlace> places = PipelineOutputParser.parse(stdout).places();

        assertThat(places.get(0).dayNumber()).isNull();
        assertThat(places.get(0).orderInDay()).isNull();
    }

    @Test
    void 장소별_주소가_있으면_함께_읽고_없으면_null이다() {
        // 게시물 설명·화면에 적힌 주소는 좌표를 찾을 때 이름보다 먼저 쓴다(#61).
        PipelineOutput output = PipelineOutputParser.parse("""
                {"title": "해리단길", "places": [
                  {"name": "요미우돈교자", "region": "부산", "address": "부산 해운대구 우동1로 45 1층"},
                  {"name": "해리단길", "region": "부산"}
                ]}
                """);

        assertThat(output.places().get(0).address()).isEqualTo("부산 해운대구 우동1로 45 1층");
        assertThat(output.places().get(1).address()).isNull();
    }

    @Test
    void 단계별_시간을_함께_파싱하고_없으면_빈_값으로_둔다() {
        // #194: 추출 41초 중 어디가 느린지 — 파이썬이 단계마다 밀리초를 돌려준다.
        PipelineOutput withTimings = PipelineOutputParser.parse("""
                {"title": "t", "places": [], "timings": {"download": 28100, "frames": 1200, "gemini": 10600}}
                """);
        assertThat(withTimings.timings()).containsEntry("download", 28100L).containsEntry("gemini", 10600L);

        PipelineOutput without = PipelineOutputParser.parse("""
                {"title": "t", "places": []}
                """);
        assertThat(without.timings()).isEmpty();
    }

    @Test
    void Python_자원_값을_파싱하고_Java가_잰_프로세스_시간을_더한다() {
        // #311: Rust 비교 기준값 — CPU·최대 메모리·요청 준비 시간
        PipelineOutput output = PipelineOutputParser.parse("""
                {"title": "t", "places": [], "resources": {"cpuUserMs": 310, "maxRssKib": 41000, "buildPartsUs": 950}}
                """).withProcessWallMs(12000L);

        assertThat(output.resources())
                .containsEntry("cpuUserMs", 310L)
                .containsEntry("maxRssKib", 41000L)
                .containsEntry("buildPartsUs", 950L)
                .containsEntry("processWallMs", 12000L);
        assertThat(PipelineOutputParser.parse("""
                {"title": "t", "places": []}
                """).resources()).isEmpty();
    }

    @Test
    void 일차_후보_수를_읽고_없으면_null이며_실행_시간을_붙여도_유지된다() {
        PipelineOutput output = PipelineOutputParser.parse("""
                {"title": null, "places": [], "candidateCount": 3}
                """);

        assertThat(output.candidateCount()).isEqualTo(3);
        assertThat(output.withProcessWallMs(10).candidateCount()).isEqualTo(3);
        assertThat(PipelineOutputParser.parse("""
                {"title": null, "places": []}
                """).candidateCount()).isNull();
        assertThat(new PipelineOutput("t", List.of()).candidateCount()).isNull();
    }
}

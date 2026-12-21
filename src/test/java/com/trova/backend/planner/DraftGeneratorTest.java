package com.trova.backend.planner;

import com.trova.backend.entity.SavedPlace;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DraftGeneratorTest {

    private final GeminiJsonClient gemini = mock(GeminiJsonClient.class);
    private final DraftGenerator generator = new DraftGenerator(gemini);

    private static SavedPlace place(long id, String name, String category, String periods) {
        SavedPlace p = mock(SavedPlace.class);
        lenient().when(p.getId()).thenReturn(id);
        lenient().when(p.getPlaceName()).thenReturn(name);
        lenient().when(p.getCategory()).thenReturn(category);
        lenient().when(p.getLatitude()).thenReturn(35.2);
        lenient().when(p.getLongitude()).thenReturn(128.9);
        lenient().when(p.getOpeningPeriods()).thenReturn(periods);
        return p;
    }

    private final List<SavedPlace> places = List.of(
            place(1, "수로왕릉", "attraction", null),
            place(2, "밀양돼지국밥", "restaurant", null),
            place(3, "연지공원", "attraction", null));

    private static final String VALID = """
            {"days":[{"day":1,"items":[{"placeId":2,"start":"12:00","end":"13:00"},{"placeId":1,"start":"10:00","end":"11:30"}]},
                     {"day":2,"items":[]}],
             "excluded":[{"placeId":3,"reason":"동선에서 멀어요"}]}
            """;

    @Test
    void 형식이_맞으면_한_번에_초안을_만들고_시각순으로_정렬한다() {
        when(gemini.generateJson(anyString(), eq(DraftGenerator.OPERATION))).thenReturn(Optional.of(VALID));

        DraftGenerator.Result r = generator.generate(2, null, places, List.of());

        assertThat(r.geminiCalls()).isEqualTo(1);
        DraftGenerator.Draft d = r.draft().orElseThrow();
        assertThat(d.days().get(0).items()).extracting(DraftGenerator.Item::name).containsExactly("수로왕릉", "밀양돼지국밥");
        assertThat(d.days().get(0).items().get(0).start()).isEqualTo(LocalTime.of(10, 0));
        assertThat(d.excluded()).extracting(DraftGenerator.Excluded::reason).containsExactly("동선에서 멀어요");
        assertThat(d.lodging()).singleElement().asString().contains("1일차").contains("밀양돼지국밥");
        assertThat(d.assumptions()).anyMatch(a -> a.contains("날짜를 몰라"));
        verify(gemini, never()).generateJson(anyString(), eq(DraftGenerator.REPAIR_OPERATION));
    }

    @Test
    void 장소가_빠지면_이유를_알려_한_번_더_받는다() {
        String missing = """
                {"days":[{"day":1,"items":[{"placeId":1,"start":"10:00","end":"11:00"}]}],"excluded":[]}
                """;
        when(gemini.generateJson(anyString(), eq(DraftGenerator.OPERATION))).thenReturn(Optional.of(missing));
        when(gemini.generateJson(contains("빠진 placeId [2, 3]"), eq(DraftGenerator.REPAIR_OPERATION)))
                .thenReturn(Optional.of(VALID));

        DraftGenerator.Result r = generator.generate(2, null, places, List.of());

        assertThat(r.geminiCalls()).isEqualTo(2);
        assertThat(r.draft()).isPresent();
    }

    @Test
    void 다시_받아도_틀리면_초안을_만들지_않는다() {
        String unknown = """
                {"days":[{"day":1,"items":[{"placeId":99,"start":"10:00","end":"11:00"}]}],"excluded":[]}
                """;
        when(gemini.generateJson(anyString(), anyString())).thenReturn(Optional.of(unknown));

        DraftGenerator.Result r = generator.generate(2, null, places, List.of());

        assertThat(r.draft()).isEmpty();
        assertThat(r.geminiCalls()).isEqualTo(2);
        assertThat(r.failure()).contains("목록에 없는 placeId 99");
    }

    @Test
    void 요청_일수_밖의_날이나_거꾸로_된_시각은_형식_오류다() {
        assertThat(DraftGenerator.parse("""
                {"days":[{"day":3,"items":[]}],"excluded":[]}""", 2, null, places).error()).contains("day는 1~2");
        assertThat(DraftGenerator.parse("""
                {"days":[{"day":1,"items":[{"placeId":1,"start":"12:00","end":"11:00"},{"placeId":2,"start":"13:00","end":"14:00"},{"placeId":3,"start":"15:00","end":"16:00"}]}],"excluded":[]}""",
                2, null, places).error()).contains("시각이 잘못됨");
    }

    @Test
    void 날짜가_있으면_휴무일을_프롬프트에_알려준다() {
        // 월요일(Google day 1)만 쉬는 국밥집, 2026-10-05는 월요일
        String closedMonday = "[" + java.util.stream.IntStream.of(0, 2, 3, 4, 5, 6)
                .mapToObj(d -> "{\"open\":{\"day\":" + d + ",\"hour\":10,\"minute\":0},\"close\":{\"day\":" + d + ",\"hour\":20,\"minute\":0}}")
                .reduce((a, b) -> a + "," + b).orElse("") + "]";
        List<SavedPlace> withHours = List.of(place(2, "밀양돼지국밥", "restaurant", closedMonday));

        String prompt = DraftGenerator.prompt(2, LocalDate.of(2026, 10, 4), withHours, List.of("지역별로 날을 나누세요."));
        assertThat(prompt).contains("- 지역별로 날을 나누세요.\n- 모든 장소는");

        assertThat(prompt).contains("1일차=2026-10-04(일)").contains("휴무: 2일차");
    }

    @Test
    void 저장용_JSON은_날짜와_시각을_문자열로_쓴다() {
        when(gemini.generateJson(anyString(), anyString())).thenReturn(Optional.of(VALID));
        DraftGenerator.Draft d = generator.generate(2, LocalDate.of(2026, 10, 10), places, List.of()).draft().orElseThrow();

        String json = DraftGenerator.toJson(d);

        assertThat(json).contains("\"date\":\"2026-10-10\"").contains("\"start\":\"10:00\"");
    }

    @Test
    void 저장한_JSON을_다시_읽으면_같은_초안이다() {
        when(gemini.generateJson(anyString(), eq(DraftGenerator.OPERATION))).thenReturn(Optional.of(VALID));
        DraftGenerator.Draft d = generator.generate(2, LocalDate.of(2026, 10, 5), places, List.of()).draft().orElseThrow();

        assertThat(DraftGenerator.fromJson(DraftGenerator.toJson(d))).isEqualTo(d);
        assertThat(DraftGenerator.toJson(d, List.of("고침"), List.of("남음"))).contains("\"fixes\":[\"고침\"]")
                .contains("\"problems\":[\"남음\"]");
    }

    @Test
    void 규칙_수정은_지금_초안과_문제를_알려_한_번_부른다() {
        when(gemini.generateJson(anyString(), eq(DraftGenerator.OPERATION))).thenReturn(Optional.of(VALID));
        DraftGenerator.Draft d = generator.generate(2, null, places, List.of()).draft().orElseThrow();
        when(gemini.generateJson(contains("[반드시] 수로왕릉 휴무"), eq(DraftGenerator.RULE_REPAIR_OPERATION)))
                .thenReturn(Optional.of(VALID));

        DraftGenerator.Result r = generator.repairRules(2, null, places, List.of(), d, List.of("[반드시] 수로왕릉 휴무"));

        assertThat(r.geminiCalls()).isEqualTo(1);
        assertThat(r.draft()).isPresent();
        verify(gemini).generateJson(contains("\"placeId\":1"), eq(DraftGenerator.RULE_REPAIR_OPERATION));
    }

    @Test
    void 영상_속_숙소가_있으면_그날_마지막_장소에서_가까운_숙소를_안내한다() {
        SavedPlace near = place(7, "가까운 숙소", "lodging", null);
        SavedPlace far = mock(SavedPlace.class);
        lenient().when(far.getPlaceName()).thenReturn("먼 숙소");
        lenient().when(far.getLatitude()).thenReturn(37.5);
        lenient().when(far.getLongitude()).thenReturn(127.0);
        DraftGenerator.Item last = new DraftGenerator.Item(1L, "수로왕릉", "attraction", LocalTime.of(10, 0), LocalTime.of(11, 0), 35.2, 128.9);
        List<DraftGenerator.Day> days = List.of(new DraftGenerator.Day(1, null, List.of(last)), new DraftGenerator.Day(2, null, List.of()));

        assertThat(DraftGenerator.lodging(days, List.of(far, near))).containsExactly("1일차 숙소: 가까운 숙소(영상 속 숙소)");
        assertThat(DraftGenerator.lodging(days, List.of()))
                .containsExactly("1일차 숙소는 아직 정하지 않았어요. 마지막 장소(수로왕릉) 근처를 추천해요.");
    }

    @Test
    void 숙소_안내를_버튼용_칸으로도_내고_lodging_문장과_같은_날_같은_숙소를_가리킨다() {
        SavedPlace stay = place(7, "애월 호텔", "lodging", null);
        lenient().when(stay.getRegion()).thenReturn("제주");
        lenient().when(stay.getAddress()).thenReturn("제주특별자치도 제주시 애월읍");
        lenient().when(stay.getLatitude()).thenReturn(33.46);
        lenient().when(stay.getLongitude()).thenReturn(126.31);
        SavedPlace lastPlace = place(1, "수로왕릉", "attraction", null);
        lenient().when(lastPlace.getRegion()).thenReturn("김해");
        DraftGenerator.Item last = new DraftGenerator.Item(1L, "수로왕릉", "attraction", LocalTime.of(10, 0), LocalTime.of(11, 0), 35.2, 128.9);
        List<DraftGenerator.Day> days = List.of(new DraftGenerator.Day(1, null, List.of(last)),
                new DraftGenerator.Day(2, null, List.of(last)), new DraftGenerator.Day(3, null, List.of()));

        assertThat(DraftGenerator.lodgingHints(days, List.of(stay), java.util.Map.of(1L, lastPlace)))
                .containsExactly(
                        new DraftGenerator.LodgingHint(1, "VIDEO", null, "애월 호텔", 33.46, 126.31, "제주", true),
                        new DraftGenerator.LodgingHint(2, "VIDEO", null, "애월 호텔", 33.46, 126.31, "제주", true));
        // 마지막 날은 숙소가 없다. 미정이면 마지막 장소 좌표·지역이고 국내 판정은 좌표로 한다.
        assertThat(DraftGenerator.lodgingHints(days, List.of(), java.util.Map.of(1L, lastPlace)))
                .containsExactly(
                        new DraftGenerator.LodgingHint(1, "UNDECIDED", "수로왕릉", null, 35.2, 128.9, "김해", true),
                        new DraftGenerator.LodgingHint(2, "UNDECIDED", "수로왕릉", null, 35.2, 128.9, "김해", true));
    }

    @Test
    void 숙소_장소_정보를_모르면_지역과_국내_여부가_null이다() {
        DraftGenerator.Item last = new DraftGenerator.Item(9L, "어딘가", null, LocalTime.of(10, 0), LocalTime.of(11, 0), null, null);
        List<DraftGenerator.Day> days = List.of(new DraftGenerator.Day(1, null, List.of(last)), new DraftGenerator.Day(2, null, List.of()));

        assertThat(DraftGenerator.lodgingHints(days, List.of(), java.util.Map.of()))
                .containsExactly(new DraftGenerator.LodgingHint(1, "UNDECIDED", "어딘가", null, null, null, null, null));
    }

    @Test
    void 초안_JSON에_lodging_문장은_그대로_두고_lodgingHints를_더한다() throws Exception {
        DraftGenerator.Draft draft = new DraftGenerator.Draft(List.of(), List.of(),
                List.of("1일차 숙소: 애월 호텔(영상 속 숙소)"), List.of(),
                List.of(new DraftGenerator.LodgingHint(1, "VIDEO", null, "애월 호텔", 33.46, 126.31, "제주", true),
                        new DraftGenerator.LodgingHint(2, "UNDECIDED", "오설록", null, 33.3, 126.29, "서귀포", true)));

        String json = DraftGenerator.toJson(draft);
        com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);

        assertThat(root.path("lodging").get(0).asText()).isEqualTo("1일차 숙소: 애월 호텔(영상 속 숙소)");
        assertThat(root.path("lodgingHints").get(0).toString()).isEqualTo(
                "{\"day\":1,\"kind\":\"VIDEO\",\"placeName\":\"애월 호텔\",\"latitude\":33.46,\"longitude\":126.31,"
                        + "\"region\":\"제주\",\"domestic\":true}");
        assertThat(root.path("lodgingHints").get(1).toString()).isEqualTo(
                "{\"day\":2,\"kind\":\"UNDECIDED\",\"nearName\":\"오설록\",\"latitude\":33.3,\"longitude\":126.29,"
                        + "\"region\":\"서귀포\",\"domestic\":true}");
        assertThat(DraftGenerator.fromJson(json).lodgingHints()).isEqualTo(draft.lodgingHints());
    }

    @Test
    void 예전에_저장한_초안_JSON은_lodgingHints가_빈_목록이다() {
        String old = "{\"days\":[],\"excluded\":[],\"lodging\":[\"1일차 숙소는 아직 정하지 않았어요.\"],\"assumptions\":[]}";

        DraftGenerator.Draft draft = DraftGenerator.fromJson(old);

        assertThat(draft.lodging()).containsExactly("1일차 숙소는 아직 정하지 않았어요.");
        assertThat(draft.lodgingHints()).isEmpty();
    }

    @Test
    void 앱에_보이는_숙소_가정_제외_이유_문구에는_대시가_없다() {
        String dashed = """
                {"days":[{"day":1,"items":[{"placeId":1,"start":"10:00","end":"11:30"},{"placeId":2,"start":"12:00","end":"13:00"}]},
                         {"day":2,"items":[]}],
                 "excluded":[{"placeId":3,"reason":"동선에서 멀어요 — 이번 일정에서 뺐어요."}]}
                """;
        when(gemini.generateJson(anyString(), eq(DraftGenerator.OPERATION))).thenReturn(Optional.of(dashed));

        DraftGenerator.Draft d = generator.generate(2, null, places, List.of()).draft().orElseThrow();

        assertThat(d.excluded()).extracting(DraftGenerator.Excluded::reason)
                .containsExactly("동선에서 멀어요, 이번 일정에서 뺐어요.");
        assertThat(d.lodging()).containsExactly("1일차 숙소는 아직 정하지 않았어요. 마지막 장소(밀양돼지국밥) 근처를 추천해요.");
        List<String> appTexts = new java.util.ArrayList<>(d.lodging());
        appTexts.addAll(d.assumptions());
        d.excluded().forEach(e -> appTexts.add(e.reason()));
        assertThat(appTexts).allSatisfy(text -> assertThat(text).doesNotContain("—", "–", "--", " - "));
        verify(gemini).generateJson(contains("reason에는 대시"), eq(DraftGenerator.OPERATION));
    }
}

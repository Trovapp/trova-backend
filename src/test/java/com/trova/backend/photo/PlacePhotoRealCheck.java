package com.trova.backend.photo;

import com.google.genai.Client;
import com.trova.backend.config.SpringAiConfig;
import com.trova.backend.entity.Place;
import com.trova.backend.geocoding.KakaoKeywordSearchResponse;
import com.trova.backend.geocoding.KakaoLocalApiClientImpl;
import com.trova.backend.photo.KakaoImageSearchClient.KakaoImage;
import com.trova.backend.planner.GeminiJsonClientImpl;
import com.trova.backend.recommendation.GooglePlacesApiClientImpl;
import com.trova.backend.recommendation.GooglePlacesNearbySearchResponse;
import com.trova.backend.service.ApiCallLogService;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.mock;

/**
 * 실제 키로 돌리는 확인(T51) — 기본 테스트에서는 건너뛴다. TROVA_PHOTO_REAL_CHECK=1과 키 환경 변수를 줄 때만 돈다.
 * DB를 쓰지 않는다. 결과는 build/photo-check/(gitignore)에 사람이 보는 표(HTML)로 남긴다(키는 쓰지 않는다). 레포에 올리지 않는다.
 *
 * 국내: 카카오 로컬 키워드 검색으로 장소를 정한 뒤 KakaoPhotoSelector를 그대로 돌린다(카카오·Gemini 호출).
 * 해외: 구글 Text Search로 장소 ID를 찾고 사진 2장씩 받는다(사진 파일 요청 = 장소 수 × 2).
 */
@EnabledIfEnvironmentVariable(named = "TROVA_PHOTO_REAL_CHECK", matches = "1")
class PlacePhotoRealCheck {

    // 흔한 이름 식당·체인점 지점·관광지·카페를 섞은 50곳(검색어, 카카오 로컬 첫 결과를 장소로 쓴다).
    static final List<String> DOMESTIC = List.of(
            "경복궁", "남산서울타워", "롯데월드타워 서울스카이", "북촌한옥마을", "광장시장",
            "해운대해수욕장", "감천문화마을", "광안리해수욕장", "자갈치시장", "태종대",
            "성산일출봉", "한라산 성판악", "우도 서빈백사", "협재해수욕장", "천지연폭포",
            "전주한옥마을", "불국사", "첨성대", "안동하회마을", "남이섬",
            "스타벅스 더종로R점", "스타벅스 해운대달맞이길점", "투썸플레이스 연남점", "이디야커피 강남역점", "블루보틀 성수",
            "맥도날드 서울역점", "교촌치킨 연남점", "BBQ 홍대점", "명랑핫도그 명동점", "파리바게뜨 광화문점",
            "어니언 성수", "카페 노티드 청담", "테라로사 강릉본점", "봉봉방앗간 강릉", "앤트러사이트 합정",
            "명동교자 본점", "우래옥", "을지면옥", "광장시장 순희네빈대떡", "진주집 여의도",
            "할매국밥 부산 범일동", "돼지국밥 쌍둥이 부산", "개미집 낙곱새 부산", "자매국수 제주", "올래국수 제주",
            "김밥천국 신촌점", "엄마손칼국수 강남", "원조할매순대국 홍대", "고향식당 전주", "삼거리식당 서울");

    static final List<String> OVERSEAS = List.of(
            "Ichiran Ramen Tenjin Fukuoka", "Izuhara Hachimangu Shrine Tsushima", "Eiffel Tower Paris");

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " 환경 변수가 필요합니다");
        }
        return value;
    }

    @Test
    void 국내_50곳_카카오_사진_거르기_결과를_표로_남긴다() throws IOException {
        ApiCallLogService log = mock(ApiCallLogService.class);
        KakaoLocalApiClientImpl kakaoLocal = new KakaoLocalApiClientImpl(env("KAKAO_REST_API_KEY"));
        Client client = new SpringAiConfig().geminiClient(env("GEMINI_API_KEY"));
        GoogleGenAiChatModel chatModel = GoogleGenAiChatModel.builder()
                .genAiClient(client)
                .options(GoogleGenAiChatOptions.builder().model(SpringAiConfig.MODEL).build())
                .toolCallingManager(ToolCallingManager.builder().build())
                .retryTemplate(new RetryTemplate(RetryPolicy.withMaxRetries(0)))
                .observationRegistry(ObservationRegistry.NOOP)
                .build();
        KakaoPhotoSelector selector = new KakaoPhotoSelector(kakaoLocal,
                new KakaoImageSearchClientImpl(env("KAKAO_REST_API_KEY")), new ImageFetcherImpl(),
                new GeminiPhotoPicker(new GeminiJsonClientImpl(chatModel, log, null)), log);

        StringBuilder rows = new StringBuilder();
        int found = 0;
        int shown = 0;
        int index = 0;
        for (String query : DOMESTIC) {
            index++;
            List<KakaoKeywordSearchResponse.Document> docs = kakaoLocal.searchKeyword(query).documents();
            if (docs == null || docs.isEmpty()) {
                rows.append(row(index, query, "카카오 로컬에서 못 찾음", null));
                continue;
            }
            KakaoKeywordSearchResponse.Document doc = docs.get(0);
            Place place = new Place("check-" + index, doc.placeName(), lastCategory(doc.categoryName()), null, null, null,
                    Double.parseDouble(doc.y()), Double.parseDouble(doc.x()),
                    doc.roadAddressName() == null || doc.roadAddressName().isBlank() ? doc.addressName() : doc.roadAddressName());
            KakaoPhotoSelector.Selection selection = selector.select(place);
            if (selection.outcome() == KakaoPhotoSelector.Outcome.FOUND) {
                found++;
                shown += selection.picked().size();
            }
            rows.append(row(index, query + " → " + doc.placeName() + " (" + place.getAddress() + ")",
                    selection.outcome() + " · 검색어 \"" + selection.query() + "\""
                            + (selection.note() == null ? "" : " · " + selection.note()), selection));
        }
        String html = page("국내 50곳 카카오 사진 거르기 (" + LocalDate.now() + ")",
                "사진을 보여 준 장소 " + found + "/" + DOMESTIC.size() + ", 보여 준 사진 " + shown + "장", rows.toString());
        // 제3자 블로그 주소가 수백 건 담기므로 레포(public)에 넣지 않는다 — build/ 아래(gitignore)에만 쓴다.
        Path out = Path.of("build", "photo-check", "kakao-50.html");
        Files.createDirectories(out.getParent());
        Files.writeString(out, html, StandardCharsets.UTF_8);
        System.out.println("PHOTO_CHECK written " + out.toAbsolutePath() + " found=" + found + " shown=" + shown);
    }

    @Test
    void 해외_3곳_구글_사진을_확인한다() {
        // 손으로 돌리는 확인이라 서버 월 상한(DB)은 세지 않는다.
        GooglePlacesApiClientImpl places = new GooglePlacesApiClientImpl(env("GOOGLE_PLACES_API_KEY"), null);
        GooglePlacePhotoClientImpl photos = new GooglePlacePhotoClientImpl(env("GOOGLE_PLACES_API_KEY"));
        int mediaRequests = 0;
        for (String query : OVERSEAS) {
            List<GooglePlacesNearbySearchResponse.Place> found = places.searchText(query).places();
            if (found == null || found.isEmpty()) {
                System.out.println("PHOTO_CHECK google " + query + " → 장소 없음");
                continue;
            }
            GooglePlacesNearbySearchResponse.Place place = found.get(0);
            boolean domestic = KoreaRegion.isDomestic(place.formattedAddress(),
                    place.location() == null ? null : place.location().latitude(),
                    place.location() == null ? null : place.location().longitude());
            List<GooglePlacePhotoClient.GooglePhotoRef> refs = photos.listPhotos(place.id());
            System.out.println("PHOTO_CHECK google " + query + " → " + place.formattedAddress()
                    + " domestic=" + domestic + " photos=" + refs.size());
            for (GooglePlacePhotoClient.GooglePhotoRef ref : refs.stream().limit(2).toList()) {
                String uri = photos.photoUri(ref.name(), PlacePhotoService.GOOGLE_MAX_WIDTH_PX);
                mediaRequests++;
                String author = ref.authors().isEmpty() ? "-" : ref.authors().get(0).displayName();
                System.out.println("PHOTO_CHECK   uri=" + (uri == null ? "null" : uri.substring(0, Math.min(60, uri.length())) + "…")
                        + " author=" + author + " " + ref.widthPx() + "x" + ref.heightPx());
            }
        }
        System.out.println("PHOTO_CHECK google media requests=" + mediaRequests);
    }

    private static String lastCategory(String categoryName) {
        if (categoryName == null) {
            return null;
        }
        String[] parts = categoryName.split(">");
        return parts[parts.length - 1].strip();
    }

    private static String row(int index, String place, String summary, KakaoPhotoSelector.Selection selection) {
        StringBuilder cells = new StringBuilder();
        if (selection != null) {
            for (KakaoPhotoSelector.Judged judged : selection.trace()) {
                if (judged.reason() == null) {
                    cells.append(cell(judged.image(), "선택", true));
                }
            }
            for (KakaoPhotoSelector.Judged judged : selection.trace()) {
                if (judged.reason() != null && !judged.reason().startsWith("후보 수")) {
                    cells.append(cell(judged.image(), judged.reason(), false));
                }
            }
        }
        return "<section><h2>" + index + ". " + esc(place) + "</h2><p>" + esc(summary)
                + "</p><p class=\"verdict\">사람 판정: <span>__</span></p><div class=\"grid\">" + cells + "</div></section>\n";
    }

    private static String cell(KakaoImage image, String label, boolean picked) {
        return "<figure class=\"" + (picked ? "picked" : "dropped") + "\"><a href=\"" + esc(image.imageUrl())
                + "\"><img loading=\"lazy\" src=\"" + esc(image.thumbnailUrl()) + "\"></a><figcaption>"
                + esc(label) + "<br><a href=\"" + esc(image.docUrl()) + "\">" + esc(image.displaySitename() == null ? "원본" : image.displaySitename())
                + "</a> · " + image.width() + "x" + image.height() + "</figcaption></figure>";
    }

    private static String page(String title, String summary, String body) {
        return """
                <!doctype html><html lang="ko"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <title>%s</title><style>
                body{font-family:system-ui,sans-serif;margin:16px;background:#fff;color:#111}
                h2{font-size:16px;margin:24px 0 4px} p{margin:2px 0;font-size:13px;color:#444}
                .grid{display:flex;flex-wrap:wrap;gap:8px;margin-top:6px}
                figure{margin:0;width:140px;font-size:11px} img{width:130px;height:130px;object-fit:cover;border-radius:6px}
                .picked img{outline:3px solid #1a7f37} .dropped img{opacity:.45}
                .verdict span{font-weight:600}
                </style></head><body><h1>%s</h1><p>%s · 초록 테두리 = 최종 선택, 흐린 것 = 탈락(아래 까닭). 썸네일은 카카오 미리보기, 누르면 원본 이미지.</p>
                %s</body></html>
                """.formatted(esc(title), esc(title), esc(summary), body);
    }

    private static String esc(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}

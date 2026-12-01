package com.trova.backend.photo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trova.backend.planner.GeminiJsonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 규칙을 통과한 후보 축소본을 장소 정보와 함께 Gemini에 한 번에 보내 "이 장소를 알아볼 수 있는 사진"을 고르게 한다(T51).
 * 장소당 한 번만 부른다(결과는 PlacePhotoService가 저장). 실패하거나 답을 못 읽으면 빈 값 — 부르는 쪽은 사진 칸을 숨긴다.
 */
@Component
public class GeminiPhotoPicker {

    private static final Logger log = LoggerFactory.getLogger(GeminiPhotoPicker.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String OPERATION = "place-photo-pick";
    static final int MAX_PICKS = 3;

    private final GeminiJsonClient geminiJsonClient;

    public GeminiPhotoPicker(GeminiJsonClient geminiJsonClient) {
        this.geminiJsonClient = geminiJsonClient;
    }

    /** picks: 고른 후보 번호(좋은 순, 최대 3). reasons: 후보 번호별 한 줄 판단(뺀 까닭 포함, 확인 표용). */
    public record Picks(List<Integer> picks, Map<Integer, String> reasons) {
    }

    public record PlaceInfo(String name, String category, String address) {
    }

    public Optional<Picks> pick(PlaceInfo place, List<byte[]> jpegImages) {
        if (jpegImages.isEmpty()) {
            return Optional.of(new Picks(List.of(), Map.of()));
        }
        return geminiJsonClient.generateJson(prompt(place, jpegImages.size()), jpegImages, OPERATION)
                .flatMap(json -> parse(json, jpegImages.size()));
    }

    static String prompt(PlaceInfo place, int count) {
        return """
                너는 여행 앱의 장소 사진 검수자다. 아래 장소의 상세 화면 위쪽에 보여 줄 사진을 고른다.
                장소 이름: %s
                분류: %s
                주소: %s

                이미지 %d장을 순서대로 보냈다(첫 이미지가 0번). 이 장소를 처음 가는 사람이 "여기구나" 하고 알아볼 수 있는 사진만 고른다.
                고를 것: 이 장소의 외관·간판·입구, 실내 모습, 관광지라면 대표 풍경. 식당·카페는 이 가게에서 찍은 것이 분명한 실내나 대표 메뉴.
                뺄 것: 다른 장소나 다른 지점으로 보이는 것, 지도·약도·캡처·메뉴판·전단·광고·로고·글자가 대부분인 이미지,
                사람 얼굴이 중심인 사진, 흐리거나 어두운 사진, 어느 장소인지 알 수 없는 평범한 음식·물건 사진, 서로 거의 같은 사진.
                확실하지 않으면 빼라. 고를 것이 없으면 빈 배열이 맞다.

                JSON 하나로만 답한다:
                {"picks":[좋은 순서의 번호, 최대 %d개], "reasons":{"번호":"한 줄 판단(고른 까닭 또는 뺀 까닭)"}}
                """.formatted(nullToDash(place.name()), nullToDash(place.category()), nullToDash(place.address()),
                count, MAX_PICKS);
    }

    static Optional<Picks> parse(String json, int count) {
        try {
            JsonNode root = MAPPER.readTree(stripFence(json));
            JsonNode picksNode = root.path("picks");
            if (!picksNode.isArray()) {
                return Optional.empty();
            }
            Set<Integer> picks = new LinkedHashSet<>();
            for (JsonNode node : picksNode) {
                Integer index = toIndex(node);
                if (index != null && index >= 0 && index < count && picks.size() < MAX_PICKS) {
                    picks.add(index);
                }
            }
            Map<Integer, String> reasons = new HashMap<>();
            root.path("reasons").properties().forEach(entry -> {
                try {
                    reasons.put(Integer.parseInt(entry.getKey().trim()), entry.getValue().asText());
                } catch (NumberFormatException ignored) {
                    // 번호가 아닌 키는 버린다.
                }
            });
            return Optional.of(new Picks(new ArrayList<>(picks), reasons));
        } catch (Exception e) {
            log.warn("사진 고르기 응답을 읽지 못함: {}", e.getMessage());
            return Optional.empty();
        }
    }

    // 프롬프트의 reasons 키가 문자열("번호")이라 picks도 ["2","5"]처럼 문자열로 오는 경우가 있다(실제 확인에서 15곳이 0장 처리됨).
    private static Integer toIndex(JsonNode node) {
        if (node.isNumber() && node.canConvertToInt()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            try {
                return Integer.parseInt(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String stripFence(String text) {
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstLine = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstLine > 0 && lastFence > firstLine) {
                return trimmed.substring(firstLine + 1, lastFence);
            }
        }
        return trimmed;
    }

    private static String nullToDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}

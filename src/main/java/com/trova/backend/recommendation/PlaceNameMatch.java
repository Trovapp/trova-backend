package com.trova.backend.recommendation;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 외부 장소 검색 결과가 우리가 찾던 가게인지 이름으로 확인한다. 좌표만 보고 가장 가까운(또는 첫) 결과를 고르면
 * 같은 건물의 다른 가게가 잡혀 리뷰 요약에 설빙 리뷰가 섞였다(안드로이드 사용성 테스트 2026-11-12, #414).
 * 지점명("서울명동성당점")은 떼고 상호(브랜드)만 비교한다 — 한쪽 이름이 다른 쪽을 포함하면 같은 가게로 본다.
 */
public final class PlaceNameMatch {

    private PlaceNameMatch() {
    }

    public static boolean sameBusiness(String wanted, String found) {
        if (wanted == null || found == null) {
            return true; // 비교할 이름이 없으면 막지 않는다(예전 동작).
        }
        String a = brand(wanted);
        String b = brand(found);
        if (a.isEmpty() || b.isEmpty()) {
            return true;
        }
        return a.contains(b) || b.contains(a);
    }

    /**
     * 모델이 낸 이름(검색한 이름)과 카카오 결과 이름이 같은 곳을 가리키는지(#625). 카카오 키워드 검색은 없는 가게도
     * 비슷한 다른 가게를 1등으로 돌려준다("목포 구름토스트" → 이삭토스트 목포신흥점). 괄호 안·지점 단어("…점")·띄어쓰기·기호를
     * 빼고 한쪽이 다른 쪽을 포함하면 같다고 본다. 짧은 쪽이 한 글자이거나 "토스트"·"시장" 같은 일반명사뿐이면 같다고 보지 않는다.
     */
    public static boolean matchesSearchedName(String wanted, String found) {
        if (wanted == null || found == null) {
            return false;
        }
        String a = searchKey(wanted);
        String b = searchKey(found);
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        boolean wantedShorter = a.length() <= b.length();
        String shorter = wantedShorter ? a : b;
        String longer = wantedShorter ? b : a;
        return shorter.length() >= 2 && !SEARCH_GENERIC.contains(shorter) && longer.contains(shorter);
    }

    /**
     * 카카오 1등 대신 아래 순위 결과를 고를 때 쓰는 좁은 비교(PR #626 검토). 결과 이름이 검색 이름을 포함할 때만 같다고 본다 —
     * "망원시장 고로케"를 찾았는데 아래 순위에 "망원시장"이 있다고 그 시장을 고르면 안 된다. 결과가 "상호 지점점"이나
     * "상호(지점점)"이면 검색 이름이 지점명+상호(또는 상호+지점명)와 같을 때도 인정한다("두물머리 연핫도그" ↔ "연핫도그(두물머리점)").
     */
    public static boolean resultContainsSearchedName(String wanted, String found) {
        if (wanted == null || found == null) {
            return false;
        }
        String a = searchKey(wanted);
        String b = searchKey(found);
        if (a.length() < 2 || b.isEmpty() || SEARCH_GENERIC.contains(a) || SEARCH_GENERIC.contains(b)) {
            return false;
        }
        if (b.contains(a)) {
            return true;
        }
        String branch = branchOf(found);
        return !branch.isEmpty() && (a.equals(branch + b) || a.equals(b + branch));
    }

    /** 결과 이름의 지점명("두물머리점" → "두물머리"). 괄호 안과 여러 단어 중 지점 단어에서 찾는다. 없으면 빈 문자열. */
    private static String branchOf(String name) {
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String spaced = PARENTHESES.matcher(normalized).replaceAll(" $1 ").trim();
        String[] tokens = spaced.split("\\s+");
        if (tokens.length < 2) {
            return "";
        }
        return Arrays.stream(tokens).filter(PlaceNameMatch::isBranchToken)
                .map(t -> t.substring(0, t.length() - 1))
                .collect(Collectors.joining())
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    // "…점"으로 끝나도 지점이 아니라 업종인 단어. 두 글자 단어는 "강서점"(지점)과 "…서점"(업종)을 가릴 수 없어 정확히 같을 때만 본다.
    private static final Set<String> BUSINESS_JEOM_WORDS = Set.of("서점", "주점", "반점", "매점", "상점");
    private static final List<String> BUSINESS_JEOM_SUFFIXES = List.of(
            "정육점", "편의점", "음식점", "백화점", "전문점", "제과점", "문구점", "잡화점", "할인점");

    /** 여러 단어 이름에서 떼어 낼 지점 단어인가("광화문점"·"본점"은 예, "정육점"·"편의점"·"서점"은 아니오). */
    static boolean isBranchToken(String token) {
        if (!token.endsWith("점") || BUSINESS_JEOM_WORDS.contains(token)) {
            return false;
        }
        return BUSINESS_JEOM_SUFFIXES.stream().noneMatch(token::endsWith);
    }

    private static final Set<String> SEARCH_GENERIC = Set.of(
            "카페", "식당", "베이커리", "호텔", "매장", "토스트", "시장", "빵집", "맛집", "분식", "치킨", "피자", "횟집",
            "국수", "커피", "주차장", "공원", "해변", "마을");

    private static String searchKey(String name) {
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String withoutParentheses = PARENTHESES.matcher(normalized).replaceAll(" ").trim();
        String[] tokens = withoutParentheses.split("\\s+");
        String joined = tokens.length > 1
                ? Arrays.stream(tokens).filter(t -> !isBranchToken(t)).collect(Collectors.joining())
                : tokens[0];
        if (joined.isEmpty()) {
            joined = String.join("", tokens);
        }
        return joined.replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static final Pattern PARENTHESES = Pattern.compile("\\(([^()]*)\\)");
    private static final Set<String> GENERIC = Set.of("카페", "식당", "베이커리", "호텔", "매장");
    // 붙여 쓴 이름에서 상호와 지점의 경계를 추측하지 않고 확인된 표기만 연결한다.
    private static final Map<String, String> CONFIRMED_NAMES = Map.of(
            "교보문고광화문점", "교보문고광화문",
            "명동성당점", "이삭토스트명동성당점",
            "이삭토스트서울명동성당점", "이삭토스트명동성당점");

    private record CatalogName(List<String> words, List<String> qualifiers) {
        static CatalogName parse(String name) {
            String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            List<String> qualifiers = PARENTHESES.matcher(normalized).results()
                    .map(result -> result.group(1).strip()).toList();
            List<String> words = Arrays.stream(PARENTHESES.matcher(normalized).replaceAll(" ")
                            .split("[^\\p{L}\\p{N}]+"))
                    .filter(word -> !word.isEmpty()).toList();
            return new CatalogName(words, qualifiers);
        }

        boolean hasCompatibleQualifiers(CatalogName other) {
            if (qualifiers.equals(other.qualifiers)) {
                return true;
            }
            if (!qualifiers.isEmpty() && !other.qualifiers.isEmpty()) {
                return false;
            }
            CatalogName annotated = qualifiers.isEmpty() ? other : this;
            // 괄호를 생략해도 되는 것으로 확인된 표기만 허용한다.
            return annotated.words.equals(List.of("경포호")) && annotated.qualifiers.equals(List.of("鏡浦湖"));
        }
    }

    public static boolean sameCatalogName(String wanted, String found) {
        if (wanted == null || found == null) {
            return false;
        }
        CatalogName left = CatalogName.parse(wanted);
        CatalogName right = CatalogName.parse(found);
        if (left.words.stream().allMatch(GENERIC::contains) || right.words.stream().allMatch(GENERIC::contains) || !left.hasCompatibleQualifiers(right)) {
            return false;
        }
        String fullA = String.join("", left.words);
        String fullB = String.join("", right.words);
        if (CONFIRMED_NAMES.getOrDefault(fullA, fullA).equals(CONFIRMED_NAMES.getOrDefault(fullB, fullB))) {
            return true;
        }
        // 브랜드를 첫 단어로 추측하지 않는다. 마지막 지점 토큰을 제외한 식별 토큰이 모두 일치해야 한다.
        if (left.words.size() < 2 || right.words.size() < 2) {
            return false;
        }
        List<String> coreA = left.words.subList(0, left.words.size() - 1);
        List<String> coreB = right.words.subList(0, right.words.size() - 1);
        if (!coreA.equals(coreB)) {
            return false;
        }
        String lastA = left.words.getLast();
        String lastB = right.words.getLast();
        if (!lastA.endsWith("점") && !lastB.endsWith("점")) {
            return lastA.equals(lastB);
        }
        String branchA = branchName(lastA, coreA);
        String branchB = branchName(lastB, coreB);
        return !branchA.isEmpty() && !branchB.isEmpty() && (branchA.equals(branchB)
                || withoutRegion(branchA).equals(branchB) || withoutRegion(branchB).equals(branchA));
    }

    private static String branchName(String word, List<String> core) {
        return word.replaceFirst(core.equals(List.of("스타벅스")) ? "r?점$" : "점$", "");
    }

    private static String withoutRegion(String branch) {
        return branch.replaceFirst("^(서울|강남|부산|대구|인천|광주|대전|울산|세종|제주)", "");
    }

    /** 공백·기호를 지우고 소문자로, 여러 단어면 "…점"으로 끝나는 지점 단어를 뗀다. */
    static String brand(String name) {
        String[] tokens = name.trim().split("\\s+");
        String joined = tokens.length > 1
                ? Arrays.stream(tokens).filter(t -> !t.endsWith("점")).collect(Collectors.joining())
                : tokens[0];
        if (joined.isEmpty()) {
            joined = String.join("", tokens);
        }
        return joined.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(Locale.ROOT);
    }

    /** 검색어로 쓸 상호 — 지점 단어("…점")를 뗀 원래 이름(띄어쓰기 유지). */
    public static String brandQuery(String name) {
        String[] tokens = name.trim().split("\\s+");
        if (tokens.length <= 1) {
            return name.trim();
        }
        String joined = Arrays.stream(tokens).filter(t -> !t.endsWith("점")).collect(Collectors.joining(" "));
        return joined.isEmpty() ? name.trim() : joined;
    }
}

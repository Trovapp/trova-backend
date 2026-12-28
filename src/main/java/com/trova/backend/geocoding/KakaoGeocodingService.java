package com.trova.backend.geocoding;

import com.trova.backend.recommendation.PlaceNameMatch;
import com.trova.backend.service.ApiCallLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class KakaoGeocodingService {

    // 주소 좌표에서 이름 검색 반경 — 같은 건물·바로 옆 가게까지만(너무 넓으면 동명 다른 지점이 잡힌다).
    static final int ADDRESS_NEARBY_RADIUS_METERS = 300;

    private static final Logger log = LoggerFactory.getLogger(KakaoGeocodingService.class);

    private final KakaoLocalApiClient kakaoLocalApiClient;
    private final ApiCallLogService apiCallLogService;

    public KakaoGeocodingService(KakaoLocalApiClient kakaoLocalApiClient, ApiCallLogService apiCallLogService) {
        this.kakaoLocalApiClient = kakaoLocalApiClient;
        this.apiCallLogService = apiCallLogService;
    }

    public GeocodingResult geocode(
            List<String> nameCandidates, String region, Set<String> usedCoordinateKeys, Long jobId
    ) {
        return geocode(nameCandidates, region, null, usedCoordinateKeys, jobId);
    }

    /**
     * address: 게시물 설명·화면에 작성자가 직접 적은 주소(없으면 null). 있으면 이름보다 먼저 쓴다(#61) —
     * 이름 검색이 실패해 지역 중심 좌표로 떨어지던 곳(예: 요미우돈교자)도 정확한 위치를 얻는다.
     * 주소 좌표 근처에서 이름을 찾으면 그 장소 정보를, 못 찾으면 주소 좌표를 쓴다. 주소 검색이 실패하면 기존 흐름.
     */
    public GeocodingResult geocode(
            List<String> nameCandidates, String region, String address, Set<String> usedCoordinateKeys, Long jobId
    ) {
        GeocodingResult matched = searchCandidates(nameCandidates, region, address, jobId);
        if (matched.latitude() != null) {
            return matched;
        }
        return resolveRegionFallback(nameCandidates, region, usedCoordinateKeys, jobId);
    }

    /**
     * 주소·이름 후보로만 찾는다. usedCoordinateKeys를 쓰지 않아 장소마다 독립적이므로 여러 장소를 동시에 불러도 안전하다
     * (PlaceExtractionService가 병렬로 부른다, #7). 못 찾으면 빈 결과 — 지역 중심 폴백은 resolveRegionFallback이 맡는다.
     */
    public GeocodingResult searchCandidates(List<String> nameCandidates, String region, String address, Long jobId) {
        if (address != null && !address.isBlank()) {
            GeocodingResult byAddress = geocodeByAddress(nameCandidates, address, jobId);
            if (byAddress.latitude() != null) {
                return byAddress;
            }
        }
        boolean hasRegion = region != null && !region.isBlank();

        // STT/화면 텍스트 오인식으로 name이 정확히 매칭 안 될 수 있음 — Gemini가 함께
        // 제안한 대안 철자 후보들을 순서대로 시도해서, 실제 카카오 DB에 존재하는(=검색
        // 결과가 나오는) 첫 후보를 채택한다. 후보를 지어내는 게 아니라 실존 여부를
        // 카카오 검색으로 검증하는 것이므로, 다 실패해도 지금보다 나빠지진 않는다.
        // 결과 이름이 검색한 이름과 맞는지도 본다(#625) — 맞는 결과가 있는 첫 후보를 쓰고, 어느 후보도 맞지 않으면
        // 예전처럼 결과가 나온 첫 후보의 1등을 쓰되 "이름 불일치"를 남긴다.
        GeocodingResult firstUnmatched = null;
        String unmatchedName = null;
        for (String name : nameCandidates) {
            List<KakaoKeywordSearchResponse.Document> documents = searchDocuments(hasRegion ? region + " " + name : name, jobId);
            if (documents.isEmpty()) {
                continue;
            }
            int matched = indexOfMatchingName(documents, name);
            if (matched > 0) {
                log.info("카카오 1등 이름 불일치 — {}위 결과를 씁니다(검색 이름={}, 1등={}, 채택={})",
                        matched + 1, name, documents.get(0).placeName(), documents.get(matched).placeName());
            }
            if (matched >= 0) {
                return toResult(documents, matched);
            }
            if (firstUnmatched == null) {
                firstUnmatched = toResult(documents, 0);
                unmatchedName = name;
            }
        }
        if (firstUnmatched != null) {
            log.warn("이름 불일치 — 맞는 이름이 없어 카카오 1등을 그대로 씁니다(jobId={}, 검색 이름={}, 카카오 이름={}, 후보={})",
                    jobId, unmatchedName, firstUnmatched.matchedName(), nameCandidates);
            return firstUnmatched;
        }
        return GeocodingResult.empty();
    }

    /**
     * 1등은 양방향 포함 비교로 맞는지 본다. 1등을 버리고 아래 순위를 고를 때는 결과 이름이 검색 이름을 포함하는 방향만
     * 인정한다 — "망원시장 고로케"의 아래 순위 "망원시장"은 검색 이름의 일부일 뿐이다(PR #626 검토).
     */
    private static int indexOfMatchingName(List<KakaoKeywordSearchResponse.Document> documents, String name) {
        if (PlaceNameMatch.matchesSearchedName(name, documents.get(0).placeName())) {
            return 0;
        }
        for (int i = 1; i < documents.size(); i++) {
            if (PlaceNameMatch.resultContainsSearchedName(name, documents.get(i).placeName())) {
                return i;
            }
        }
        return -1;
    }

    /** chosen 결과를 채택하고, 나머지는 원래 순서대로 재검토용 대안 후보(최대 MAX_ALTERNATIVE_CANDIDATES개)로 둔다. */
    private static GeocodingResult toResult(List<KakaoKeywordSearchResponse.Document> documents, int chosen) {
        KakaoKeywordSearchResponse.Document first = documents.get(chosen);
        List<KakaoKeywordSearchResponse.Document> alternatives = new ArrayList<>(documents);
        alternatives.remove(chosen);
        return new GeocodingResult(
                Double.parseDouble(first.y()), Double.parseDouble(first.x()), first.placeName(),
                first.phone(), first.addressName(), first.roadAddressName(),
                first.categoryName(), first.placeUrl(),
                List.copyOf(alternatives.subList(0, Math.min(alternatives.size(), MAX_ALTERNATIVE_CANDIDATES))));
    }

    /**
     * 이름 후보를 전부 못 찾았을 때만 부른다. usedCoordinateKeys를 읽으므로 같은 영상 안에서는 장소 순서대로
     * 하나씩 불러야 한다 — 앞 장소의 좌표가 반영되기 전에 부르면 같은 지역 중심 좌표가 겹칠 수 있다.
     */
    public GeocodingResult resolveRegionFallback(
            List<String> nameCandidates, String region, Set<String> usedCoordinateKeys, Long jobId
    ) {
        if (region == null || region.isBlank()) {
            return GeocodingResult.empty();
        }

        // 후보를 전부 못 찾았을 때만 region만으로 재검색해서 최소한 지역 중심 좌표라도
        // 남긴다(완전 실패보다 나은 근사치). 이 결과의 matchedName은 "region" 자체에 대한
        // 검색 결과(예: "부산광역시")라 실제 장소 이름이 아니므로 절대 채택하지 않는다.
        log.info("후보 이름 전부 매칭 실패, region만으로 재검색합니다(candidates={}, region={})",
                nameCandidates, region);
        GeocodingResult fallback = search(region, jobId);
        if (fallback.latitude() == null) {
            return GeocodingResult.empty();
        }

        // region-only 검색은 "이 지역의 대표 지점 하나"를 반환할 뿐이라, 같은 영상에서
        // 이미 확정된 다른 장소와 우연히 같은 지점으로 귀결될 수 있다(예: "전주"만으로
        // 검색했더니 이 영상에 이미 있는 "전주한옥마을"이 1등으로 나오는 경우). 그 경우
        // 틀린 좌표로 다른 장소를 가리는 것보다 좌표 없이 남기는 게 낫다.
        if (usedCoordinateKeys.contains(fallback.coordinateKey())) {
            log.warn(
                    "region 폴백 결과가 같은 영상의 다른 장소와 좌표가 겹쳐 폐기합니다"
                            + "(candidates={}, region={}, lat={}, lng={})",
                    nameCandidates, region, fallback.latitude(), fallback.longitude());
            return GeocodingResult.empty();
        }

        return GeocodingResult.coordinatesOnly(fallback.latitude(), fallback.longitude());
    }

    // region-only 폴백까지 포함해 "선택 재검토" 대상으로 넘길 대안 후보 개수 상한
    // (1등 제외, 최대 이만큼만) — 토큰 절약을 위해 상위 몇 개만 본다.
    private static final int MAX_ALTERNATIVE_CANDIDATES = 4;

    private GeocodingResult geocodeByAddress(List<String> nameCandidates, String address, Long jobId) {
        long start = System.currentTimeMillis();
        KakaoAddressSearchResponse.Document point;
        try {
            KakaoAddressSearchResponse response = kakaoLocalApiClient.searchAddress(address);
            apiCallLogService.record(
                    "kakao", "address_search", jobId, System.currentTimeMillis() - start,
                    true, null, null, null, null);
            if (response == null || response.documents() == null || response.documents().isEmpty()) {
                log.info("주소 검색 결과 없음 — 이름으로 찾습니다(address={})", address);
                return GeocodingResult.empty();
            }
            point = response.documents().get(0);
        } catch (Exception e) {
            apiCallLogService.record(
                    "kakao", "address_search", jobId, System.currentTimeMillis() - start,
                    false, e.getMessage(), null, null, null);
            log.warn("카카오 주소 검색 실패(address={}) — 이름으로 찾습니다", address, e);
            return GeocodingResult.empty();
        }
        double x = Double.parseDouble(point.x());
        double y = Double.parseDouble(point.y());

        for (String name : nameCandidates) {
            long nearStart = System.currentTimeMillis();
            try {
                KakaoKeywordSearchResponse near = kakaoLocalApiClient.searchKeywordNear(name, x, y, ADDRESS_NEARBY_RADIUS_METERS);
                apiCallLogService.record(
                        "kakao", "keyword_search_near", jobId, System.currentTimeMillis() - nearStart,
                        true, null, null, null, null);
                if (near != null && near.documents() != null && !near.documents().isEmpty()) {
                    return GeocodingResult.fromDocument(near.documents().get(0));
                }
            } catch (Exception e) {
                apiCallLogService.record(
                        "kakao", "keyword_search_near", jobId, System.currentTimeMillis() - nearStart,
                        false, e.getMessage(), null, null, null);
                log.warn("주소 근처 이름 검색 실패(name={}, address={})", name, address, e);
            }
        }
        String road = point.roadAddress() != null ? point.roadAddress().addressName() : null;
        return GeocodingResult.addressOnly(y, x, point.addressName(), road);
    }

    /**
     * 같은 상호의 다른 지점을 중심 좌표 근처에서 찾는다(#414). 홍대 영상의 "Isaac Toast"가 위치 조건 없는 검색 1등인
     * 명동성당점으로 잡혔다 — 영상 속 다른 장소들의 중심 근처에 같은 상호가 있으면 그 지점을 쓴다.
     */
    public Optional<GeocodingResult> findBranchNear(String matchedName, double latitude, double longitude,
                                                    int radiusMeters, Long jobId) {
        long start = System.currentTimeMillis();
        try {
            KakaoKeywordSearchResponse near = kakaoLocalApiClient.searchKeywordNear(
                    PlaceNameMatch.brandQuery(matchedName), longitude, latitude, radiusMeters);
            apiCallLogService.record("kakao", "keyword_search_near", jobId, System.currentTimeMillis() - start,
                    true, null, null, null, null);
            if (near == null || near.documents() == null) {
                return Optional.empty();
            }
            return near.documents().stream()
                    .filter(d -> PlaceNameMatch.sameBusiness(matchedName, d.placeName()))
                    .findFirst()
                    .map(GeocodingResult::fromDocument);
        } catch (Exception e) {
            apiCallLogService.record("kakao", "keyword_search_near", jobId, System.currentTimeMillis() - start,
                    false, e.getMessage(), null, null, null);
            log.warn("중심 근처 지점 검색 실패(name={})", matchedName, e);
            return Optional.empty();
        }
    }

    private GeocodingResult search(String query, Long jobId) {
        List<KakaoKeywordSearchResponse.Document> documents = searchDocuments(query, jobId);
        return documents.isEmpty() ? GeocodingResult.empty() : toResult(documents, 0);
    }

    private static boolean hasCoordinates(KakaoKeywordSearchResponse.Document document) {
        try {
            Double.parseDouble(document.x());
            Double.parseDouble(document.y());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 키워드 검색 결과 문서들. 결과가 없거나 실패하면 빈 목록. */
    private List<KakaoKeywordSearchResponse.Document> searchDocuments(String query, Long jobId) {
        long start = System.currentTimeMillis();
        try {
            KakaoKeywordSearchResponse response = kakaoLocalApiClient.searchKeyword(query);
            apiCallLogService.record(
                    "kakao", "keyword_search", jobId, System.currentTimeMillis() - start,
                    true, null, null, null, null);
            if (response == null || response.documents() == null) {
                return List.of();
            }
            // 좌표를 읽을 수 없는 결과는 뺀다 — 채택할 때 parseDouble 예외로 장소를 통째로 잃지 않게.
            return response.documents().stream().filter(KakaoGeocodingService::hasCoordinates).toList();
        } catch (Exception e) {
            apiCallLogService.record(
                    "kakao", "keyword_search", jobId, System.currentTimeMillis() - start,
                    false, e.getMessage(), null, null, null);
            log.warn("카카오 지오코딩 실패(query={}) — 좌표 없이 저장합니다", query, e);
            return List.of();
        }
    }
}

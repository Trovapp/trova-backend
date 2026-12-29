package com.trova.backend.controller;

import com.trova.backend.entity.JobStatus;
import com.trova.backend.entity.ProcessingJob;
import com.trova.backend.entity.ProcessingStage;
import com.trova.backend.entity.SavedPlace;
import com.trova.backend.entity.User;
import com.trova.backend.photo.KoreaRegion;
import com.trova.backend.repository.ProcessingJobRepository;
import com.trova.backend.repository.SavedPlaceRepository;
import com.trova.backend.repository.SavedPlaceListRow;
import com.trova.backend.repository.VideoHistoryRow;
import com.trova.backend.pipeline.ItineraryPipelineRunner;
import com.trova.backend.service.AiUsageLimits;
import com.trova.backend.service.CurrentUserService;
import com.trova.backend.service.FoundPlaceNameStore;
import com.trova.backend.service.ItineraryEditService;
import com.trova.backend.service.ItineraryGenerationService;
import com.trova.backend.service.PlaceRelocateService;
import com.trova.backend.service.VideoKey;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.core.task.TaskRejectedException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/places")
public class PlacesController {

    private static final Set<String> VALID_DIRECTIONS = Set.of("UP", "DOWN");

    private final UserListReads listReads;
    private final CurrentUserService currentUserService;
    private final SavedPlaceRepository savedPlaceRepository;
    private final ProcessingJobRepository processingJobRepository;
    private final ItineraryGenerationService itineraryGenerationService;
    private final ItineraryEditService itineraryEditService;

    private final FoundPlaceNameStore foundPlaceNameStore;
    private final PlaceRelocateService placeRelocateService;
    private final AiUsageLimits aiUsageLimits;

    public PlacesController(
            CurrentUserService currentUserService,
            SavedPlaceRepository savedPlaceRepository,
            ProcessingJobRepository processingJobRepository,
            ItineraryGenerationService itineraryGenerationService,
            ItineraryEditService itineraryEditService,
            FoundPlaceNameStore foundPlaceNameStore,
            PlaceRelocateService placeRelocateService,
            UserListReads listReads,
            AiUsageLimits aiUsageLimits
    ) {
        this.aiUsageLimits = aiUsageLimits;
        this.listReads = listReads;
        this.currentUserService = currentUserService;
        this.savedPlaceRepository = savedPlaceRepository;
        this.processingJobRepository = processingJobRepository;
        this.itineraryGenerationService = itineraryGenerationService;
        this.itineraryEditService = itineraryEditService;
        this.foundPlaceNameStore = foundPlaceNameStore;
        this.placeRelocateService = placeRelocateService;
    }

    public record PlaceResponse(
            Long id, Long jobId, String placeName, String region, String category,
            Double latitude, Double longitude, String sourceUrl, String title,
            String sourcePlatform, String createdAt, Integer dayNumber, Integer orderInDay,
            String phone, String address, String roadAddress,
            String kakaoCategoryName, String kakaoPlaceUrl,
            // 영상에서 말한 내용(#104). 없으면 빈 배열.
            List<String> videoNotes,
            // 다른 지점일 수 있을 때 영상 근처의 같은 가게 지점 이름(#414). 없으면 null.
            String nearbyBranchName,
            // 국내면 true, 해외면 false, 주소·좌표가 없어 모르면 null(예약 연결 업체 고르기).
            Boolean domestic
    ) {
        static Boolean domestic(String address, String roadAddress, Double latitude, Double longitude) {
            return KoreaRegion.domesticOrNull(address != null ? address : roadAddress, latitude, longitude);
        }

        public String getAddressSource() {
            return address == null && roadAddress == null ? null : "ANALYSIS_RESULT";
        }

        // 목록은 조회한 행에서 바로 만든다 — 장소마다 엔티티를 다시 읽으면(N+1) 목록이 수 초로 느려진다(#580).
        // 두 변환의 모든 필드가 같은지는 PlaceListProjectionTest가 확인한다. 필드를 더하면 둘 다 고친다.
        static PlaceResponse from(SavedPlaceListRow place) {
            return new PlaceResponse(
                    place.id(), place.jobId(), place.placeName(), place.region(), place.category(),
                    place.latitude(), place.longitude(), place.sourceUrl(), place.title(),
                    place.sourcePlatform().name(), place.createdAt().toString(), place.dayNumber(), place.orderInDay(),
                    place.phone(), place.address(), place.roadAddress(), place.kakaoCategoryName(), place.kakaoPlaceUrl(),
                    place.videoNoteLines(), place.nearbyBranchName(),
                    domestic(place.address(), place.roadAddress(), place.latitude(), place.longitude())
            );
        }

        // 단건·수정 응답용.
        static PlaceResponse from(SavedPlace place) {
            return new PlaceResponse(
                    place.getId(), place.getProcessingJob().getId(), place.getPlaceName(), place.getRegion(),
                    place.getCategory(), place.getLatitude(), place.getLongitude(), place.getSourceUrl(),
                    place.getTitle(), place.getSourcePlatform().name(), place.getCreatedAt().toString(),
                    place.getDayNumber(), place.getOrderInDay(),
                    place.getPhone(), place.getAddress(), place.getRoadAddress(),
                    place.getKakaoCategoryName(), place.getKakaoPlaceUrl(),
                    place.getVideoNotes(), place.getNearbyBranchName(),
                    domestic(place.getAddress(), place.getRoadAddress(), place.getLatitude(), place.getLongitude())
            );
        }
    }

    public record PendingJobResponse(
            Long jobId, String sourceUrl, String title, String sourcePlatform, String status, String createdAt,
            String currentStage, Integer progressPercent, String stageMessage,
            // 분석이 끝나기 전에 파이프라인이 먼저 찾은 장소 이름(#51). 아직 없으면 빈 배열.
            List<String> foundPlaceNames,
            // 실패 이유 코드. 장소를 못 찾았으면 NO_PLACES(#55), Gemini 하루 한도 소진이면 AI_QUOTA(#63),
            // 인스타그램 속도 제한이면 SOURCE_RATE_LIMITED(#65), 비공개·삭제·로그인 필요면 SOURCE_UNAVAILABLE(#257), 그 외 null.
            String failureReason
    ) {
        static PendingJobResponse from(ProcessingJob job, List<String> foundPlaceNames) {
            ProcessingStage stage = job.getCurrentStage();
            return new PendingJobResponse(
                    job.getId(), job.getSourceUrl(), job.getTitle(), job.getSourcePlatform().name(),
                    job.getStatus().name(), job.getCreatedAt().toString(),
                    stage != null ? stage.name() : null,
                    stage != null ? stage.percent() : null,
                    stage != null ? stage.message() : null,
                    foundPlaceNames,
                    job.isNoPlacesFailure() ? "NO_PLACES"
                            : job.isAiQuotaFailure() ? "AI_QUOTA"
                            : job.isSourceRateLimitFailure() ? "SOURCE_RATE_LIMITED"
                            : job.isNoMediaFailure() ? "NO_MEDIA"
                            : job.isSourceUnavailableFailure() ? "SOURCE_UNAVAILABLE"
                            : job.isNotPlaceContentFailure() ? "NOT_PLACE_CONTENT" : null
            );
        }
    }

    public record MoveDayRequest(Integer dayNumber) {
    }

    public record ReorderRequest(String direction) {
    }

    // placeId: 장소 검색(GET /api/places/search) 결과의 id
    public record RelocateRequest(Long placeId) {
    }

    // limit: 홈 미리보기처럼 최근 몇 개만 필요한 화면용(#571). 없거나 0이면 전체, 음수는 잘못된 요청.
    @GetMapping
    public List<PlaceResponse> list(Authentication authentication, @RequestParam(required = false) Integer limit) {
        // 음수를 그대로 subList에 넘기면 IllegalArgumentException으로 500이 난다 — 조회 전에 400으로 막는다.
        if (limit != null && limit < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit은 0 이상이어야 합니다");
        }
        Long userId = currentUserService.resolveUserId(authentication);
        List<PlaceResponse> places = listReads.places(userId, () -> {
            List<SavedPlaceListRow> rows = savedPlaceRepository.findListRowsByUserId(userId);
            // 같은 영상의 결과가 여러 개면 대표 결과의 장소만 내려준다(#87).
            return VideoResults.latestRows(rows).stream().map(PlaceResponse::from).toList();
        });
        return recent(places, limit);
    }

    // 목록은 최근 저장 순이라 앞에서 자르면 최근 N개다. 캐시된 목록은 그대로 두고 응답만 자른다.
    private static List<PlaceResponse> recent(List<PlaceResponse> places, Integer limit) {
        if (limit == null || limit == 0 || limit >= places.size()) {
            return places;
        }
        return places.subList(0, limit);
    }

    @GetMapping("/videos/{jobId}/history")
    public ResponseEntity<List<VideoHistoryRow>> history(Authentication authentication, @PathVariable Long jobId) {
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findByIdAndUser(jobId, user)
                .map(anchor -> ResponseEntity.ok(savedPlaceRepository.findVideoHistory(user.getId(),
                        VideoKey.of(anchor.getSourceUrl()), VideoKey.YOUTUBE, VideoKey.INSTAGRAM)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/videos/{jobId}/history/{resultId}")
    public ResponseEntity<List<PlaceResponse>> historyResult(
            Authentication authentication, @PathVariable Long jobId, @PathVariable Long resultId) {
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findByIdAndUser(jobId, user).map(anchor -> {
            List<SavedPlaceListRow> rows = savedPlaceRepository.findListRowsByUserIdAndJobId(user.getId(), resultId);
            if (rows.isEmpty() || !ShareUrl.videoKey(anchor.getSourceUrl())
                    .equals(ShareUrl.videoKey(rows.getFirst().jobSourceUrl()))) {
                return ResponseEntity.notFound().<List<PlaceResponse>>build();
            }
            return ResponseEntity.ok(rows.stream().map(PlaceResponse::from).toList());
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/pending")
    public List<PendingJobResponse> pending(Authentication authentication) {
        Long userId = currentUserService.resolveUserId(authentication);
        // FAILED도 포함한다 — 실패한 job은 SavedPlace가 안 생겨서, 여기서 빼면
        // 사용자 입장에서 요청이 이유 없이 사라진 것처럼 보인다.
        List<ProcessingJob> jobs = processingJobRepository.findByUserIdAndStatusIn(
                userId, List.of(JobStatus.PENDING, JobStatus.PROCESSING, JobStatus.FAILED));
        return hideSupersededFailures(userId, jobs).stream()
                .map(job -> PendingJobResponse.from(job, foundPlaceNameStore.get(job.getId())))
                .toList();
    }

    /**
     * 실패 카드는 그 영상의 가장 최근 작업이 실패일 때만 보여준다(#83). 운영에서 9월 초 실패한 영상들이 나중에
     * 다시 분석돼 성공했는데도 실패 카드가 영상 기록 맨 위에 계속 남았고, 30초 간격으로 두 번 실패한 영상은
     * 카드가 두 장이었다. 이후 작업(성공·처리 중·더 최근 실패)이 있으면 예전 실패는 목록에서만 뺀다 — 데이터는 지우지 않는다.
     * 같은 영상인지는 정식 주소로 비교한다(#49 이전 작업은 ?si= 같은 꼬리가 붙어 저장돼 있다).
     */
    private List<ProcessingJob> hideSupersededFailures(Long userId, List<ProcessingJob> jobs) {
        if (jobs.stream().noneMatch(job -> job.getStatus() == JobStatus.FAILED)) {
            // 처리 목록은 분석 중 몇 초마다 폴링된다 — 실패가 없으면 전체 작업 조회를 하지 않는다.
            return jobs;
        }
        Map<String, Long> latestJobIdByVideo = new HashMap<>();
        for (ProcessingJob job : processingJobRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId)) {
            latestJobIdByVideo.merge(ShareUrl.videoKey(job.getSourceUrl()), job.getId(), Math::max);
        }
        return jobs.stream()
                .filter(job -> job.getStatus() != JobStatus.FAILED
                        || job.getId().equals(latestJobIdByVideo.get(ShareUrl.videoKey(job.getSourceUrl()))))
                .toList();
    }


    @DeleteMapping("/pending/{jobId}")
    public ResponseEntity<Void> deletePendingJob(Authentication authentication, @PathVariable Long jobId) {
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findByIdAndUser(jobId, user)
                .map(job -> {
                    // 진행 중인(PENDING/PROCESSING) job은 아직 파이프라인이 돌고 있어서 지금
                    // 지우면 완료 후 되살아나거나 orphan 데이터가 남을 수 있다 — 실패해서
                    // 더 이상 진행되지 않는 job만 삭제를 허용한다.
                    if (job.getStatus() != JobStatus.FAILED) {
                        return ResponseEntity.status(409).<Void>build();
                    }
                    processingJobRepository.delete(job);
                    return ResponseEntity.noContent().<Void>build();
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}")
    public ResponseEntity<PlaceResponse> get(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        return savedPlaceRepository.findByIdAndUser(id, user)
                .map(place -> ResponseEntity.ok(PlaceResponse.from(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        return savedPlaceRepository.findByIdAndUser(id, user)
                .map(place -> {
                    savedPlaceRepository.delete(place);
                    return ResponseEntity.noContent().<Void>build();
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PatchMapping("/{id}/day")
    public ResponseEntity<PlaceResponse> moveDay(
            Authentication authentication, @PathVariable Long id, @RequestBody MoveDayRequest body
    ) {
        if (body == null || body.dayNumber() == null || body.dayNumber() < 1) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return itineraryEditService.moveToDay(id, user, body.dayNumber())
                .map(place -> ResponseEntity.ok(PlaceResponse.from(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // 위치를 못 찾은 장소를 사용자가 검색으로 고른 실제 장소로 바로잡는다(#217). 앱의 "위치 확인 필요" 모아 보기에서 쓴다.
    @PatchMapping("/{id}/location")
    public ResponseEntity<PlaceResponse> relocate(
            Authentication authentication, @PathVariable Long id, @RequestBody RelocateRequest body
    ) {
        if (body == null || body.placeId() == null) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return placeRelocateService.relocate(id, user, body.placeId())
                .map(place -> ResponseEntity.ok(PlaceResponse.from(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PatchMapping("/{id}/order")
    public ResponseEntity<PlaceResponse> reorder(
            Authentication authentication, @PathVariable Long id, @RequestBody ReorderRequest body
    ) {
        if (body == null || body.direction() == null || !VALID_DIRECTIONS.contains(body.direction())) {
            return ResponseEntity.badRequest().build();
        }
        User user = currentUserService.resolve(authentication);
        return itineraryEditService.reorder(id, user, body.direction())
                .map(place -> ResponseEntity.ok(PlaceResponse.from(place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/videos/{jobId}/days/{day}/optimize-route")
    public ResponseEntity<List<PlaceResponse>> optimizeRoute(
            Authentication authentication, @PathVariable Long jobId, @PathVariable int day
    ) {
        User user = currentUserService.resolve(authentication);
        return itineraryEditService.optimizeRoute(jobId, user, day)
                .map(places -> ResponseEntity.ok(places.stream().map(PlaceResponse::from).toList()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/videos/{jobId}/itinerary")
    public ResponseEntity<Void> generateItinerary(Authentication authentication, @PathVariable Long jobId) {
        User user = currentUserService.resolve(authentication);
        return processingJobRepository.findById(jobId)
                .filter(job -> job.getUser().getId().equals(user.getId()))
                .filter(job -> job.getStatus() == JobStatus.DONE)
                .map(job -> {
                    // 일정 생성은 파이썬이 Gemini를 부르는 부가 기능이다(ADR 0079). 받기 전에 사용자 하루 횟수와 부가 몫을 잡고
                    // 없으면 429와 안내 문장.
                    int reserved = ItineraryPipelineRunner.EXPECTED_GEMINI_CALLS;
                    aiUsageLimits.consumeVideoItinerary(user.getId(), reserved);
                    try {
                        itineraryGenerationService.generate(jobId);
                    } catch (TaskRejectedException rejected) {
                        aiUsageLimits.refundVideoItinerary(user.getId(), reserved);
                        throw rejected;
                    }
                    return ResponseEntity.accepted().<Void>build();
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}

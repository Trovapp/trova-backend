package com.trova.backend.controller;

import com.trova.backend.entity.Place;
import com.trova.backend.entity.User;
import com.trova.backend.photo.PhotoView;
import com.trova.backend.photo.PlacePhotoService;
import com.trova.backend.repository.PlaceRepository;
import com.trova.backend.service.CurrentUserService;
import com.trova.backend.service.DailyQuotaService;
import com.trova.backend.service.TripService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;

/**
 * 장소 상세의 사진(T51). 상세 응답과 분리해 상세가 느려지지 않게 한다. 사진이 없거나 실패하면 200 + 빈 배열 —
 * 앱은 사진 칸을 숨긴다. 장소 자체가 없거나 볼 수 없으면 상세와 같이 404·403.
 */
@RestController
public class PlacePhotoController {

    public record PlacePhotosResponse(List<PhotoView> photos) {
        static ResponseEntity<PlacePhotosResponse> of(List<PhotoView> photos) {
            return ResponseEntity.ok(new PlacePhotosResponse(photos));
        }
    }

    private final CurrentUserService currentUserService;
    private final PlaceRepository placeRepository;
    private final TripService tripService;
    private final PlacePhotoService placePhotoService;
    private final DailyQuotaService dailyQuotaService;

    public PlacePhotoController(
            CurrentUserService currentUserService,
            PlaceRepository placeRepository,
            TripService tripService,
            PlacePhotoService placePhotoService,
            DailyQuotaService dailyQuotaService
    ) {
        this.currentUserService = currentUserService;
        this.placeRepository = placeRepository;
        this.tripService = tripService;
        this.placePhotoService = placePhotoService;
        this.dailyQuotaService = dailyQuotaService;
    }

    @GetMapping("/api/places/{id}/photos")
    public ResponseEntity<PlacePhotosResponse> placePhotos(Authentication authentication, @PathVariable Long id) {
        Long userId = currentUserService.resolveUserId(authentication);
        return placeRepository.findById(id)
                .map(place -> PlacePhotosResponse.of(placePhotoService.photos(userId, place)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/trip-places/{id}/photos")
    public ResponseEntity<PlacePhotosResponse> tripPlacePhotos(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        return tripService.findLinkedTripPlace(user, id)
                .map(link -> PlacePhotosResponse.of(photosOf(user, link.place())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 영상 장소는 구글 ID가 없을 수 있다 — 그때만 상세(/details)와 같은 규칙으로 검색해 연결한다. 검색은 구글을 부르므로
     * 상세와 같이 사용자 장소 호출 한도를 쓰고, 한도를 넘었으면 사진만 숨긴다.
     */
    @GetMapping("/api/saved-places/{id}/photos")
    public ResponseEntity<PlacePhotosResponse> savedPlacePhotos(Authentication authentication, @PathVariable Long id) {
        User user = currentUserService.resolve(authentication);
        Optional<TripService.SavedPlaceMatch> linked = tripService.findLinkedSavedPlace(user, id);
        if (linked.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (linked.get().place().isPresent()) {
            return PlacePhotosResponse.of(photosOf(user, linked.get().place()));
        }
        try {
            dailyQuotaService.consumePlaceCall(user);
        } catch (DailyQuotaService.QuotaExceededException e) {
            return PlacePhotosResponse.of(List.of());
        }
        Optional<Place> searched;
        try {
            searched = tripService.resolveSavedPlaceForDetails(user, id).flatMap(TripService.SavedPlaceMatch::place);
        } catch (RuntimeException e) {
            // 연결 검색 실패도 사진만 숨긴다(상세는 따로 동작한다).
            searched = Optional.empty();
        }
        return PlacePhotosResponse.of(photosOf(user, searched));
    }

    private List<PhotoView> photosOf(User user, Optional<Place> place) {
        return place.map(p -> placePhotoService.photos(user.getId(), p)).orElse(List.of());
    }
}

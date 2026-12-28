package com.trova.backend.photo;

import com.trova.backend.entity.PlacePhoto;
import com.trova.backend.entity.PlacePhotoSearch;
import com.trova.backend.repository.PlacePhotoRepository;
import com.trova.backend.repository.PlacePhotoSearchRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 장소별 사진 행과 검색 상태를 한 트랜잭션에서 바꾼다(T51) — 사진만 지워지고 상태가 남는 반쪽 저장이 없게. */
@Service
public class PlacePhotoStore {

    private final PlacePhotoRepository photoRepository;
    private final PlacePhotoSearchRepository searchRepository;

    public PlacePhotoStore(PlacePhotoRepository photoRepository, PlacePhotoSearchRepository searchRepository) {
        this.photoRepository = photoRepository;
        this.searchRepository = searchRepository;
    }

    @Transactional(readOnly = true)
    public Optional<PlacePhotoSearch> findSearch(Long placeId) {
        return searchRepository.findById(placeId);
    }

    @Transactional(readOnly = true)
    public List<PlacePhoto> findPhotos(Long placeId) {
        return photoRepository.findByPlaceIdOrderByPositionAsc(placeId);
    }

    /** 새 결과로 바꾼다. photos가 비면 사진 행을 모두 지운다(결과 없음·일시 실패). */
    @Transactional
    public void replace(Long placeId, PlacePhotoSearch.Status status, LocalDateTime checkedAt,
                        String query, String note, List<PlacePhoto> photos) {
        photoRepository.deleteByPlaceId(placeId);
        photoRepository.saveAll(photos);
        PlacePhotoSearch search = searchRepository.findById(placeId).orElseGet(() -> new PlacePhotoSearch(placeId));
        search.record(status, checkedAt, query, note);
        searchRepository.save(search);
    }

    /** 사진은 그대로 두고 상태만 바꾼다(갱신 실패 시 예전 사진을 계속 보여 줄 때). */
    @Transactional
    public void touch(Long placeId, PlacePhotoSearch.Status status, LocalDateTime checkedAt, String query, String note) {
        PlacePhotoSearch search = searchRepository.findById(placeId).orElseGet(() -> new PlacePhotoSearch(placeId));
        search.record(status, checkedAt, query, note);
        searchRepository.save(search);
    }
}

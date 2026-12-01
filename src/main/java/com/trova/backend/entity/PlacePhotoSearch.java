package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 장소별 마지막 사진 검색 상태(T51). 이 행이 유효 기간 안이면 카카오·Gemini를 다시 부르지 않는다 —
 * 찾음(FOUND)은 약 30일, 결과 없음(NONE)은 짧게, 일시 실패(RETRY)는 더 짧게 둔다(재검색 폭주 방지).
 */
@Entity
@Table(name = "place_photo_searches")
public class PlacePhotoSearch {

    public enum Status { FOUND, NONE, RETRY }

    @Id
    @Column(name = "place_id")
    private Long placeId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Status status;

    @Column(name = "checked_at", nullable = false)
    private LocalDateTime checkedAt;

    @Column(name = "search_query")
    private String searchQuery;

    // 고르지 못한 까닭 등 운영 확인용 짧은 메모. 사용자에게 보이지 않는다.
    @Column(length = 200)
    private String note;

    protected PlacePhotoSearch() {
    }

    public PlacePhotoSearch(Long placeId) {
        this.placeId = placeId;
    }

    public void record(Status status, LocalDateTime checkedAt, String searchQuery, String note) {
        this.status = status;
        this.checkedAt = checkedAt;
        this.searchQuery = searchQuery;
        this.note = note == null || note.length() <= 200 ? note : note.substring(0, 200);
    }

    public Long getPlaceId() { return placeId; }
    public Status getStatus() { return status; }
    public LocalDateTime getCheckedAt() { return checkedAt; }
    public String getSearchQuery() { return searchQuery; }
    public String getNote() { return note; }
}

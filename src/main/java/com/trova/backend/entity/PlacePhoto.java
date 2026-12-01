package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 국내 장소의 걸러진 카카오 이미지 검색 결과(링크만, T51). 이미지 파일은 저장하지 않는다.
 * 구글 사진은 약관상 서버에 저장하지 않으므로 이 표에 들어오지 않는다.
 */
@Entity
@Table(name = "place_photos", indexes = @Index(name = "idx_place_photos_place", columnList = "place_id, position"))
public class PlacePhoto {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "place_id", nullable = false)
    private Long placeId;

    @Column(nullable = false, length = 20)
    private String source;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String url;

    private Integer width;

    private Integer height;

    @Column(name = "link_url", columnDefinition = "TEXT")
    private String linkUrl;

    @Column(name = "site_name")
    private String siteName;

    @Column(nullable = false)
    private int position;

    @Column(name = "fetched_at", nullable = false)
    private LocalDateTime fetchedAt;

    protected PlacePhoto() {
    }

    public PlacePhoto(Long placeId, String source, String url, Integer width, Integer height,
                      String linkUrl, String siteName, int position, LocalDateTime fetchedAt) {
        this.placeId = placeId;
        this.source = source;
        this.url = url;
        this.width = width;
        this.height = height;
        this.linkUrl = linkUrl;
        this.siteName = siteName;
        this.position = position;
        this.fetchedAt = fetchedAt;
    }

    public Long getId() { return id; }
    public Long getPlaceId() { return placeId; }
    public String getSource() { return source; }
    public String getUrl() { return url; }
    public Integer getWidth() { return width; }
    public Integer getHeight() { return height; }
    public String getLinkUrl() { return linkUrl; }
    public String getSiteName() { return siteName; }
    public int getPosition() { return position; }
    public LocalDateTime getFetchedAt() { return fetchedAt; }
}

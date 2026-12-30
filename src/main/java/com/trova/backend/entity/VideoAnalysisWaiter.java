package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 같은 영상 분석이 끝나기를 기다리는 작업 한 줄(#718, ADR 0083). 대표가 끝나면 대기열에 다시 넣고 지운다.
 * 대표 서버가 죽어도 줄이 DB에 남아 다른 서버가 깨운다. parkToken은 다시 올라올 때마다 바뀌어,
 * 깨운 뒤 지울 때 그 사이 다시 올라온 줄을 지우지 않게 한다. 사용자와 연결하는 열은 없다.
 */
@Entity
@Table(name = "video_analysis_waiters",
        indexes = @Index(name = "idx_video_analysis_waiters_key", columnList = "video_key"))
public class VideoAnalysisWaiter {

    @Id
    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "video_key", nullable = false, length = 200)
    private String videoKey;

    @Column(name = "park_token", nullable = false, length = 64)
    private String parkToken;

    @Column(name = "parked_at", nullable = false)
    private LocalDateTime parkedAt;

    protected VideoAnalysisWaiter() {
    }

    public VideoAnalysisWaiter(Long jobId, String videoKey, String parkToken, LocalDateTime parkedAt) {
        this.jobId = jobId;
        this.videoKey = videoKey;
        this.parkToken = parkToken;
        this.parkedAt = parkedAt;
    }

    public void repark(String key, String token, LocalDateTime now) {
        this.videoKey = key;
        this.parkToken = token;
        this.parkedAt = now;
    }

    public Long getJobId() { return jobId; }
    public String getVideoKey() { return videoKey; }
    public String getParkToken() { return parkToken; }
    public LocalDateTime getParkedAt() { return parkedAt; }
}

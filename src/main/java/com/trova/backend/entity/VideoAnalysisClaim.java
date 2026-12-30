package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * 같은 영상의 분석을 지금 맡은 작업(대표) 한 줄(#718, ADR 0083). 서버가 여러 대여도 영상마다 대표는 하나다.
 * 대표 서버는 임대(leaseUntil)를 주기적으로 늘리고, 임대가 지나면(서버가 죽거나 오래 멈춤) 다른 서버가 이어받는다.
 * 토큰은 대표가 바뀔 때마다 새로 정해, 멈췄다 돌아온 옛 서버가 결과를 저장하거나 대표를 풀지 못하게 한다.
 * 사용자와 연결하는 열은 없다.
 */
@Entity
@Table(name = "video_analysis_claims")
public class VideoAnalysisClaim {

    // VideoKey.of(정식 주소) — "yt:<영상 id>" / "ig:<shortcode>".
    @Id
    @Column(name = "video_key", nullable = false, length = 200)
    private String videoKey;

    @Column(name = "leader_job_id", nullable = false)
    private Long leaderJobId;

    @Column(name = "owner_token", nullable = false, length = 64)
    private String ownerToken;

    // 로그·조사용. 판단에는 토큰만 쓴다.
    @Column(name = "server_id", length = 100)
    private String serverId;

    @Column(name = "lease_until", nullable = false)
    private LocalDateTime leaseUntil;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected VideoAnalysisClaim() {
    }

    public VideoAnalysisClaim(String videoKey, Long leaderJobId, String ownerToken, String serverId,
                              LocalDateTime leaseUntil, LocalDateTime createdAt) {
        this.videoKey = videoKey;
        this.leaderJobId = leaderJobId;
        this.ownerToken = ownerToken;
        this.serverId = serverId;
        this.leaseUntil = leaseUntil;
        this.createdAt = createdAt;
    }

    /** 임대가 끝난 대표를 새 작업·새 토큰으로 바꾼다. */
    public void takeOver(Long jobId, String token, String server, LocalDateTime until, LocalDateTime now) {
        this.leaderJobId = jobId;
        this.ownerToken = token;
        this.serverId = server;
        this.leaseUntil = until;
        this.createdAt = now;
    }

    public boolean isExpired(LocalDateTime now) {
        return leaseUntil.isBefore(now);
    }

    public String getVideoKey() { return videoKey; }
    public Long getLeaderJobId() { return leaderJobId; }
    public String getOwnerToken() { return ownerToken; }
    public String getServerId() { return serverId; }
    public LocalDateTime getLeaseUntil() { return leaseUntil; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}

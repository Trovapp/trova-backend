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
 * 같은 영상을 다른 사용자가 공유했을 때 AI 분석을 다시 돌리지 않으려고 남기는 분석 결과(#601, ADR 0067).
 * 파이프라인 출력(영상에서 뽑은 장소·지오코딩 결과·영상 제목)만 담는다 — 사용자가 고친 장소, 메모, 여행, 이름 같은
 * 개인 데이터는 이 표에 들어오지 않는다. 사용자와 연결하지 않으므로 탈퇴와도 상관없다.
 */
@Entity
@Table(name = "video_analysis_results",
        indexes = @Index(name = "idx_video_analysis_results_key_created", columnList = "video_key, created_at"))
public class VideoAnalysisResult {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // VideoKey.of(정식 주소) — "yt:<영상 id>" / "ig:<shortcode>".
    @Column(name = "video_key", nullable = false, length = 200)
    private String videoKey;

    // 이 결과를 만든 분석 작업(감사·관리자 조회용). 그 작업이 지워져도 결과는 공개 정보라 그대로 둔다.
    @Column(name = "source_job_id", nullable = false)
    private Long sourceJobId;

    @Column(name = "title")
    private String title;

    @Column(name = "result_json", nullable = false, columnDefinition = "text")
    private String resultJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    protected VideoAnalysisResult() {
    }

    public VideoAnalysisResult(String videoKey, Long sourceJobId, String title, String resultJson, LocalDateTime createdAt) {
        this.videoKey = videoKey;
        this.sourceJobId = sourceJobId;
        this.title = title;
        this.resultJson = resultJson;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getVideoKey() { return videoKey; }
    public Long getSourceJobId() { return sourceJobId; }
    public String getTitle() { return title; }
    public String getResultJson() { return resultJson; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}

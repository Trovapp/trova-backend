package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

@Entity
@Table(name = "processing_jobs")
public class ProcessingJob {

    // 영상에서 장소를 하나도 못 찾은 경우의 실패 문구(#55). DB 컬럼을 늘리지 않고 errorMessage에 이 문구로 남기고,
    // 응답에서 이 문구와 같으면 failureReason=NO_PLACES로 알려준다.
    public static final String NO_PLACES_MESSAGE = "영상에서 장소를 찾지 못했어요";
    // Gemini 무료 하루 한도 소진(#63). 태평양 시간 자정(한국 오후 4~5시)에 초기화되기 전엔 다시 해도 실패한다.
    public static final String AI_QUOTA_MESSAGE = "오늘 AI 분석 한도를 다 썼어요";
    // 인스타그램이 서버 IP에 속도 제한(429)을 건 경우(#65). 제한이 풀리는 시점은 알 수 없다.
    public static final String SOURCE_RATE_LIMIT_MESSAGE = "인스타그램이 잠시 요청을 막았어요";
    // 게시물에서 영상도 사진도 받지 못함(#196) — 다시 해도 같아 앱이 이유를 보여준다.
    public static final String NO_MEDIA_MESSAGE = "게시물에서 영상이나 사진을 받지 못했어요";
    // 제품 광고·요리·일상처럼 장소를 소개하지 않는 콘텐츠(#206) — 다시 해도 같다.
    public static final String NOT_PLACE_CONTENT_MESSAGE = "여행·맛집을 소개하는 영상이 아닌 것 같아요";
    // 비공개·삭제·로그인 필요라 받을 수 없는 게시물·영상(#257) — 다시 해도 같아 앱이 "다시 시도" 대신 이유를 보여준다.
    public static final String SOURCE_UNAVAILABLE_MESSAGE = "볼 수 없는 게시물이에요 (비공개·삭제·로그인 필요)";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "source_url", nullable = false)
    private String sourceUrl;

    @Column(name = "title")
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_platform", nullable = false)
    private SourcePlatform sourcePlatform;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private JobStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_stage")
    private ProcessingStage currentStage;

    @Column(name = "error_message", length = 2000)
    private String errorMessage;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    // 영상 분석이 처음 끝난 결과와 시각(#161). 분석이 끝난 뒤 일정 생성(ItineraryGenerationService)이 같은 작업의
    // status·updatedAt을 다시 바꾸므로, 관리자 대시보드의 처리 시간·분석 실패는 이 값으로 센다. 이 열이 생기기 전 작업은 null.
    @Enumerated(EnumType.STRING)
    @Column(name = "analysis_status")
    private JobStatus analysisStatus;

    @Column(name = "analysis_finished_at")
    private LocalDateTime analysisFinishedAt;

    // 다른 작업의 같은 영상 분석 결과를 재사용해 끝났으면 그 원본 작업 id(#601, ADR 0067). AI를 부르지 않았으므로
    // 링크 공유 한도에서 빠지고, 관리자 조회에서 재사용 건수를 셀 수 있다. 새로 분석했으면 null.
    @Column(name = "reused_from_job_id")
    private Long reusedFromJobId;

    // "다시 분석하기"로 만든 작업이면 true — 최근 결과를 재사용하지 않고 새로 분석한다(진행 중인 분석 합류는 허용).
    // 예전 행·일반 공유는 null.
    @Column(name = "fresh_analysis_requested")
    private Boolean freshAnalysisRequested;

    protected ProcessingJob() {
    }

    public ProcessingJob(User user, String sourceUrl, SourcePlatform sourcePlatform) {
        this.user = user;
        this.sourceUrl = sourceUrl;
        this.sourcePlatform = sourcePlatform;
        this.status = JobStatus.PENDING;
        this.retryCount = 0;
        this.createdAt = LocalDateTime.now();
        this.updatedAt = this.createdAt;
    }

    public void setTitle(String title) {
        this.title = title;
        this.updatedAt = LocalDateTime.now();
    }

    public void markProcessing() {
        this.status = JobStatus.PROCESSING;
        this.updatedAt = LocalDateTime.now();
    }

    public void updateStage(ProcessingStage stage) {
        this.currentStage = stage;
        this.updatedAt = LocalDateTime.now();
    }

    public void markDone() {
        this.status = JobStatus.DONE;
        this.updatedAt = LocalDateTime.now();
    }

    public void markFailed(String errorMessage) {
        this.status = JobStatus.FAILED;
        this.errorMessage = errorMessage;
        this.retryCount += 1;
        this.updatedAt = LocalDateTime.now();
    }

    /**
     * 영상 분석(PlaceExtractionService)이 끝났을 때. 일정 생성은 {@link #markDone()}을 쓴다.
     * 멈춘 작업 정리가 먼저 실패로 남겼어도 분석이 실제로 끝났으면 완료로 덮어쓴다(일정 생성은 분석 완료 뒤에만 시작하므로 덮을 일이 없다).
     */
    public void markAnalysisDone() {
        markDone();
        this.analysisStatus = JobStatus.DONE;
        this.analysisFinishedAt = this.updatedAt;
    }

    /** 영상 분석이 실패했거나 분석 중 멈췄을 때. 분석 결과가 이미 있으면(일정 생성 중 멈춤) 그 결과는 그대로 둔다. */
    public void markAnalysisFailed(String errorMessage) {
        markFailed(errorMessage);
        recordAnalysisResult();
    }

    /** 같은 영상의 다른 분석 결과로 끝냈다는 표시(#601). */
    public void markReusedFrom(Long sourceJobId) {
        this.reusedFromJobId = sourceJobId;
    }

    /** "다시 분석하기" — 최근 결과를 재사용하지 않는다(#601). */
    public void requestFreshAnalysis() {
        this.freshAnalysisRequested = Boolean.TRUE;
    }

    private void recordAnalysisResult() {
        if (analysisFinishedAt == null) {
            this.analysisStatus = this.status;
            this.analysisFinishedAt = this.updatedAt;
        }
    }

    public Long getId() { return id; }
    public User getUser() { return user; }
    public String getSourceUrl() { return sourceUrl; }
    public String getTitle() { return title; }
    public SourcePlatform getSourcePlatform() { return sourcePlatform; }
    public JobStatus getStatus() { return status; }
    public ProcessingStage getCurrentStage() { return currentStage; }
    public String getErrorMessage() { return errorMessage; }
    public boolean isNoPlacesFailure() { return status == JobStatus.FAILED && NO_PLACES_MESSAGE.equals(errorMessage); }
    public boolean isAiQuotaFailure() { return status == JobStatus.FAILED && AI_QUOTA_MESSAGE.equals(errorMessage); }
    public boolean isNotPlaceContentFailure() { return status == JobStatus.FAILED && NOT_PLACE_CONTENT_MESSAGE.equals(errorMessage); }
    public boolean isNoMediaFailure() { return status == JobStatus.FAILED && NO_MEDIA_MESSAGE.equals(errorMessage); }
    public boolean isSourceRateLimitFailure() { return status == JobStatus.FAILED && SOURCE_RATE_LIMIT_MESSAGE.equals(errorMessage); }
    public boolean isSourceUnavailableFailure() { return status == JobStatus.FAILED && SOURCE_UNAVAILABLE_MESSAGE.equals(errorMessage); }
    public int getRetryCount() { return retryCount; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public JobStatus getAnalysisStatus() { return analysisStatus; }
    public LocalDateTime getAnalysisFinishedAt() { return analysisFinishedAt; }
    public Long getReusedFromJobId() { return reusedFromJobId; }
    public boolean isFreshAnalysisRequested() { return Boolean.TRUE.equals(freshAnalysisRequested); }
}

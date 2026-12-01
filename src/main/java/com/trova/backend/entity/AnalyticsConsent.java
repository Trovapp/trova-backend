package com.trova.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.UUID;
import org.hibernate.annotations.ColumnDefault;

/** 사용자 행 잠금을 얻은 뒤에만 변경한다. 분석 ID는 이 전용 연결에만 보관한다. */
@Entity
@Table(name = "analytics_consents")
public class AnalyticsConsent {
    @Id
    @Column(name = "user_id")
    private Long userId;
    @Column(nullable = false)
    private long revision;
    @Column(name = "usage_consent", nullable = false)
    private boolean usageConsent;
    @Column(name = "transfer_consent", nullable = false)
    private boolean transferConsent;
    @Column(name = "analytics_id", unique = true)
    private UUID analyticsId;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
    @Column(name = "last_put_revision")
    private Long lastPutRevision;
    /** 사용자가 고른 동의 문구의 버전. 버전 도입 전(v1 앱) 행은 DDL 기본값으로 v1이 채워진다(#585). */
    @ColumnDefault("'analytics-2026-11-26-v1'")
    @Column(name = "consent_version", nullable = false, length = 64)
    private String consentVersion;

    protected AnalyticsConsent() {}

    public AnalyticsConsent(Long userId) {
        this.userId = userId;
        this.updatedAt = LocalDateTime.now();
    }

    public boolean matches(boolean usage, boolean transfer) {
        return usageConsent == usage && transferConsent == transfer;
    }

    public boolean matches(String version, boolean usage, boolean transfer) {
        return version.equals(consentVersion) && matches(usage, transfer);
    }

    public boolean isRetry(long expected, String version, boolean usage, boolean transfer) {
        return lastPutRevision != null && lastPutRevision == expected && matches(version, usage, transfer);
    }

    /** analyticsId는 호출자가 정한다. 바뀌는 이전 ID는 호출자가 먼저 삭제 대기에 등록한다. */
    public void change(String version, boolean usage, boolean transfer, UUID nextAnalyticsId, Long expectedRevision) {
        if (revision >= 9_007_199_254_740_991L) {
            throw new IllegalStateException("분석 동의 revision 상한");
        }
        consentVersion = version;
        usageConsent = usage;
        transferConsent = transfer;
        analyticsId = nextAnalyticsId;
        revision++;
        lastPutRevision = expectedRevision;
        updatedAt = LocalDateTime.now();
    }

    public long getRevision() { return revision; }
    public boolean isUsageConsent() { return usageConsent; }
    public boolean isTransferConsent() { return transferConsent; }
    public UUID getAnalyticsId() { return analyticsId; }
    public String getConsentVersion() { return consentVersion; }
}

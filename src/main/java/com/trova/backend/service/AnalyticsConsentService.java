package com.trova.backend.service;

import com.trova.backend.entity.AnalyticsConsent;
import com.trova.backend.entity.AnalyticsDeletionJob;
import com.trova.backend.repository.AnalyticsConsentRepository;
import com.trova.backend.repository.AnalyticsDeletionJobRepository;
import com.trova.backend.repository.UserRepository;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AnalyticsConsentService {
    /** 앱 PR #298: 세션 임시 번호·사용 시간·화면 이름·OS를 수집 항목에 넣어 버전을 올렸다. */
    public static final String VERSION = "analytics-2026-12-01-v2";
    private final UserRepository users;
    private final AnalyticsConsentRepository consents;
    private final AnalyticsDeletionJobRepository deletions;
    private final boolean noticeReady;

    public AnalyticsConsentService(UserRepository users, AnalyticsConsentRepository consents,
            AnalyticsDeletionJobRepository deletions, @Value("${app.analytics.notice-ready:false}") boolean noticeReady) {
        this.users = users;
        this.consents = consents;
        this.deletions = deletions;
        this.noticeReady = noticeReady;
    }

    public record Selection(String consentVersion, Long expectedRevision, Boolean usageConsent, Boolean transferConsent) {}
    public record State(String consentVersion, long revision, boolean usageConsent, boolean transferConsent,
                        UUID analyticsId, boolean noticeReady) {}

    /**
     * 조회지만 쓰기 트랜잭션이다: 오래된 동의를 처음 조회할 때 이전 ID를 삭제 대기에 넣고 끊는다.
     * 대부분의 조회는 무효화할 게 없으므로 존재 검사 쿼리 하나로 거르고, 그때만 사용자 잠금을 잡는다.
     */
    @Transactional
    public State get(Long userId) {
        invalidateStale(userId);
        return state(consents.findById(userId).orElseGet(() -> new AnalyticsConsent(userId)));
    }

    /** 오래된 버전의 동의에 남은 분석 ID는 철회와 같이 삭제 대기에 넣고 끊는다(revision +1). 잠금 전에 엔티티를 읽지 않는다. */
    private void invalidateStale(Long userId) {
        if (!consents.existsByUserIdAndConsentVersionNotAndAnalyticsIdIsNotNull(userId, VERSION)) return;
        lockUser(userId);
        consents.findById(userId).ifPresent(consent -> {
            if (!VERSION.equals(consent.getConsentVersion()) && consent.getAnalyticsId() != null) {
                enqueueDeletion(consent);
                consent.change(consent.getConsentVersion(), false, false, null, null);
            }
        });
    }

    @Transactional
    public State checkBatch(Long userId, long expectedRevision) {
        if (invalidRevision(expectedRevision)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        lockUser(userId);
        State current = get(userId);
        if (!current.noticeReady() || current.revision() != expectedRevision || !current.usageConsent()
                || !current.transferConsent() || current.analyticsId() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return current;
    }

    private boolean invalidRevision(long revision) {
        return revision < 0 || revision > 9_007_199_254_740_991L;
    }

    /** 오래된 동의 무효화는 CAS 409로 끝나도 남긴다(조회와 같은 결과). 409는 무효화 뒤에만 쓰기 없이 던진다. */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public State put(Long userId, Selection request) {
        if (request == null || !VERSION.equals(request.consentVersion())
                || request.expectedRevision() == null
                || invalidRevision(request.expectedRevision())
                || request.usageConsent() == null || request.transferConsent() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (!noticeReady && (request.usageConsent() || request.transferConsent())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        lockUser(userId);
        invalidateStale(userId);
        String version = request.consentVersion();
        boolean usage = request.usageConsent();
        boolean transfer = request.transferConsent();
        AnalyticsConsent consent = consents.findById(userId).orElseGet(() -> new AnalyticsConsent(userId));
        if (consent.getRevision() != request.expectedRevision()) {
            if (consent.isRetry(request.expectedRevision(), version, usage, transfer)) {
                return state(consent);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        if (!consent.matches(version, usage, transfer)) {
            UUID next = nextAnalyticsId(consent, usage, transfer);
            if (consent.getAnalyticsId() != null && !consent.getAnalyticsId().equals(next)) enqueueDeletion(consent);
            consent.change(version, usage, transfer, next, request.expectedRevision());
            consents.save(consent);
        }
        // 현재 인증에는 '이번 가입 흐름' 증거가 없다. 생성 시각만으로 가입을 추정하지 않는다.
        // 계약에 따라 signup은 판정 불가로 생략한다.
        return state(consent);
    }

    @Transactional
    public void revoke(Long userId) {
        lockUser(userId);
        consents.findById(userId).ifPresent(consent -> {
            if (!consent.matches(false, false) || consent.getAnalyticsId() != null) {
                enqueueDeletion(consent);
                consent.change(consent.getConsentVersion(), false, false, null, null);
            }
        });
    }

    /** 호출자의 계정 삭제 트랜잭션이 잠금을 유지하므로 PUT과 탈퇴가 교차해 ID를 잃지 않는다. */
    @Transactional
    public void withdraw(Long userId) {
        lockUser(userId);
        consents.findById(userId).ifPresent(consent -> {
            enqueueDeletion(consent);
            consents.delete(consent);
        });
    }

    private void lockUser(Long userId) {
        users.lockById(userId).orElseThrow(() -> new InsufficientAuthenticationException("사용자를 찾을 수 없습니다"));
    }

    private void enqueueDeletion(AnalyticsConsent consent) {
        if (consent.getAnalyticsId() != null) {
            deletions.save(new AnalyticsDeletionJob(consent.getAnalyticsId()));
        }
    }

    /** 현재 버전의 양쪽 동의에만 ID를 둔다. 같은 현재 버전 세대면 기존 ID를 유지하고, 버전이 바뀌면 새로 발급한다. */
    private UUID nextAnalyticsId(AnalyticsConsent consent, boolean usage, boolean transfer) {
        if (!usage || !transfer) return null;
        if (VERSION.equals(consent.getConsentVersion()) && consent.getAnalyticsId() != null) return consent.getAnalyticsId();
        return UUID.randomUUID();
    }

    /** 응답 버전은 항상 현재 버전이다. 오래된 버전의 동의는 수집을 허용하지 않는 상태로 돌려준다. */
    private State state(AnalyticsConsent consent) {
        boolean current = VERSION.equals(consent.getConsentVersion());
        return new State(VERSION, consent.getRevision(), current && consent.isUsageConsent(),
                current && consent.isTransferConsent(), current ? consent.getAnalyticsId() : null, noticeReady);
    }
}

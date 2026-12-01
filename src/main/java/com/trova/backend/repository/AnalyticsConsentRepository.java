package com.trova.backend.repository;

import com.trova.backend.entity.AnalyticsConsent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AnalyticsConsentRepository extends JpaRepository<AnalyticsConsent, Long> {
    /** 엔티티를 읽지 않고 확인한다. 잠금 전에 읽은 엔티티로 갱신하지 않기 위해서다. */
    boolean existsByUserIdAndConsentVersionNotAndAnalyticsIdIsNotNull(Long userId, String consentVersion);
}

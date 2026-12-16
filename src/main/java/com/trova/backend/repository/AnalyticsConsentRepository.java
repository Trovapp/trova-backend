package com.trova.backend.repository;

import com.trova.backend.entity.AnalyticsConsent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface AnalyticsConsentRepository extends JpaRepository<AnalyticsConsent, Long> {
    // 홈의 동의 조회는 트랜잭션 없이 한 번에, 동의 변경(사용자 잠금 뒤)은 그 트랜잭션 안에서 읽는다(ADR 0076).
    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    Optional<AnalyticsConsent> findById(Long userId);
}

package com.trova.backend.repository;

import com.trova.backend.entity.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    // 트랜잭션 밖에서는 자동 커밋 한 번으로 읽고, 안에서는 그 트랜잭션에 합류한다(ADR 0076).
    // 기본 읽기 전용 트랜잭션은 COMMIT 왕복(운영 약 31ms)을 하나 더 쓰고, 끝나면 어차피 분리된 엔티티를 돌려준다.
    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    Optional<User> findById(Long id);

    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    boolean existsById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> lockById(@Param("id") Long id);

    Optional<User> findByProviderAndProviderUserId(String provider, String providerUserId);

    @Query("select u.id from User u where u.suspendedAt is not null")
    List<Long> findSuspendedIds();
}

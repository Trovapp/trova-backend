package com.trova.backend.repository;

import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripShareLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TripShareLinkRepository extends JpaRepository<TripShareLink, Long> {
    Optional<TripShareLink> findFirstByTripAndRevokedAtIsNullOrderByCreatedAtAsc(Trip trip);

    List<TripShareLink> findByTripAndRevokedAtIsNull(Trip trip);

    Optional<TripShareLink> findByTokenAndRevokedAtIsNull(String token);

    void deleteByTrip(Trip trip);

    // 여행 삭제용(ADR 0082) — deleteByTrip은 읽은 뒤 하나씩 지운다. 이 문장은 한 번에 지운다.
    @Modifying
    @Query("delete from TripShareLink l where l.trip = :trip")
    int deleteAllOfTrip(@Param("trip") Trip trip);
}

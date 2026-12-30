package com.trova.backend.repository;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Trip;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ItineraryRepository extends JpaRepository<Itinerary, Long> {
    List<Itinerary> findByTripOrderByDay(Trip trip);
    Optional<Itinerary> findByTripAndDay(Trip trip, int day);

    /**
     * 그 일차와 여행·주인·멤버를 한 번에 읽는다(ADR 0082). 여행 findById와 일차 findByTripAndDay를 따로 읽던 두 번을 하나로.
     * 비면 여행이 없는지, 멤버가 아닌지, 일차가 없는지 모르므로 부르는 쪽이 여행을 다시 읽어 예전 응답(404·403)을 가린다.
     */
    @Query("select i from Itinerary i join fetch i.trip t join fetch t.user left join fetch t.members m left join fetch m.user "
            + "where t.id = :tripId and i.day = :day")
    Optional<Itinerary> findWithTripByTripIdAndDay(@Param("tripId") Long tripId, @Param("day") int day);

    // 여행 삭제용(ADR 0082). 장소·알림을 먼저 지운 뒤 부른다.
    @Modifying
    @Query("delete from Itinerary i where i.trip = :trip")
    int deleteAllOfTrip(@Param("trip") Trip trip);

    // 날씨 스케줄러가 예보 범위(무료 티어 5일) 안의 일차만 스캔하려고 씀.
    List<Itinerary> findByDateBetween(LocalDate from, LocalDate to);
}

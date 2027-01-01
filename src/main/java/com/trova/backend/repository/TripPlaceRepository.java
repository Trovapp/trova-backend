package com.trova.backend.repository;

import com.trova.backend.entity.Itinerary;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.TripPlace;
import com.trova.backend.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TripPlaceRepository extends JpaRepository<TripPlace, Long> {

    // 예약 표시를 한 사람의 표시 이름(예약 연결). 사용자 엔티티를 통째로 읽지 않는다.
    @Query("select u.nickname from User u where u.id = :id")
    Optional<String> findUserNickname(@Param("id") Long id);

    // 여러 장소의 체크한 사람 이름을 한 번에 읽는다(일정 다듬기·되돌리기·이름 바꾸기 응답).
    @Query("select new com.trova.backend.repository.UserNickname(u.id, u.nickname) from User u where u.id in :ids")
    List<UserNickname> findUserNicknames(@Param("ids") Collection<Long> ids);
    // 트랜잭션 밖에서는 자동 커밋으로 읽는다(ADR 0076). 그래프로 멤버 확인에 필요한 값을 한 번에 채운다.
    @EntityGraph(attributePaths = {"itinerary.trip.user", "itinerary.trip.members.user"})
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    Optional<TripPlace> findById(Long id);

    /**
     * 쓰기용(ADR 0082): 장소와 여행, 주인, 멤버의 사용자 행까지 한 번에 읽는다. findById의 그래프("members.user")는 멤버의
     * user_id만 읽고 사용자 행은 join하지 않아, 고치는 사람이 멤버이면 기록을 남길 때 사용자 행을 한 번 더 읽었다.
     */
    @Query("select tp from TripPlace tp join fetch tp.itinerary i join fetch i.trip t join fetch t.user "
            + "left join fetch t.members m left join fetch m.user where tp.id = :id")
    Optional<TripPlace> findForEdit(@Param("id") Long id);

    /**
     * 이 장소가 든 일차의 장소 전부를 화면 순서(방문 순서, 같으면 id)로, 여행·주인·멤버와 함께 한 번에 읽는다(ADR 0082).
     * findForEdit와 findByItineraryOrderByVisitOrder를 따로 읽던 두 번을 하나로. 장소가 없으면 빈 목록.
     */
    @Query("select tp from TripPlace tp join fetch tp.itinerary i join fetch i.trip t join fetch t.user "
            + "left join fetch t.members m left join fetch m.user "
            + "where i.id = (select p.itinerary.id from TripPlace p where p.id = :id) order by tp.visitOrder, tp.id")
    List<TripPlace> findDayOfPlace(@Param("id") Long id);

    // 여행 삭제용(ADR 0082) — 일차마다 읽고 하나씩 지우던 것을 문장 하나로. 여행 행을 for update로 잡은 뒤에만 부른다.
    @Modifying
    @Query("delete from TripPlace tp where tp.itinerary in (select i from Itinerary i where i.trip = :trip)")
    int deleteAllOfTrip(@Param("trip") Trip trip);

    // 방문 순서 값이 겹친 예전 데이터(T103)에서도 화면·다시 매기기·한 칸 옮기기가 같은 순서를 보도록 동순위는 id로 고정한다.
    @Query("select tp from TripPlace tp where tp.itinerary = :itinerary order by tp.visitOrder, tp.id")
    List<TripPlace> findByItineraryOrderByVisitOrder(@Param("itinerary") Itinerary itinerary);

    // 기본 EAGER 연관까지 함께 읽어 트랜잭션 밖에서도 일차별 추가 SELECT를 막는다. 동순위는 id(T103).
    @Query("select tp from TripPlace tp join fetch tp.itinerary i join fetch i.trip t join fetch t.user "
            + "where t = :trip order by i.day, tp.visitOrder, tp.id")
    List<TripPlace> findByTripOrderByDayAndVisitOrder(@Param("trip") Trip trip);

    // 빈 시간 추천(#482) — 소유자·일차 조건으로 일차와 장소를 한 번에 읽는다(SQL 1회). 남의 여행·없는 여행·없는 일차는
    // 빈 결과, 장소가 없는 일차는 placeId가 null인 한 줄이다. 정렬은 이전과 같은 방문 순서(동순위는 id로 고정).
    @Query("select new com.trova.backend.repository.GapPlaceRow("
            + "i.id, tp.id, tp.visitStartTime, tp.visitEndTime, tp.latitude, tp.longitude, tp.googlePlaceId) "
            + "from Itinerary i left join TripPlace tp on tp.itinerary = i "
            + "where i.trip.id = :tripId and exists (select 1 from Trip t join t.members m where t=i.trip and m.user.id=:userId) and i.day = :day "
            + "order by i.id, tp.visitOrder, tp.id")
    List<GapPlaceRow> findGapPlaceRows(
            @Param("tripId") Long tripId, @Param("userId") Long userId, @Param("day") int day);

    /**
     * 대안 장소(T84) — 바꿀 장소가 든 여행의 모든 장소를 권한 조건과 함께 SQL 한 번으로 읽는다(트랜잭션 없음). 예전에는
     * 사용자 행(트랜잭션)·대상 장소 findById(트랜잭션, 멤버 그래프)·여행 장소 목록을 따로 읽어 문장 3번 + COMMIT 2번이었다.
     * 권한은 TripAccess.requireMember와 같다(소유자이거나 멤버). 대상이 없거나 권한이 없으면 빈 목록 — 호출자가 이전 경로로
     * 404·403을 가린다. 정렬은 findByTripOrderByDayAndVisitOrder와 같다.
     */
    @Query("select tp from TripPlace tp join fetch tp.itinerary i join fetch i.trip t join fetch t.user "
            + "where t.id = (select i2.trip.id from TripPlace tp2 join tp2.itinerary i2 where tp2.id = :tripPlaceId) "
            + "and (t.user.id = :userId or exists (select 1 from Trip t3 join t3.members m where t3 = t and m.user.id = :userId)) "
            + "order by i.day, tp.visitOrder, tp.id")
    List<TripPlace> findTripPlacesForMember(@Param("tripPlaceId") Long tripPlaceId, @Param("userId") Long userId);

    long countByItinerary_Trip(Trip trip);

    // 여행 전체(모든 일차)의 장소 — 대안 후보에서 이미 여행에 있는 곳을 빼는 데 쓴다(#177).
    @EntityGraph(attributePaths = {"itinerary", "itinerary.trip", "itinerary.trip.user"})
    List<TripPlace> findByItinerary_Trip(Trip trip);

    // 여행 목록 요약(#123, #153) — 엔티티 대신 (여행 id, 지역)만 읽는다. TripPlace를 엔티티로 읽으면 기본 EAGER
    // 연관(일차 → 여행 → 사용자) 때문에 장소가 있는 일차마다 SELECT가 하나씩 더 나갔다(일차 10개에 13개, 테스트 실측).
    // "같은 수면 먼저 나온 지역" 기준을 저장 순서가 아니라 일차·방문 순서로 고정한다.
    @ListQueryTimeout
    @Query("select new com.trova.backend.repository.TripRegion(i.trip.id, tp.region) from TripPlace tp join tp.itinerary i "
            + "where i.trip.id in :tripIds order by i.trip.id, i.day, tp.visitOrder, tp.id")
    List<TripRegion> findRegionsByTripIdIn(@Param("tripIds") Collection<Long> tripIds);

    // 상세 조회의 카탈로그 연결은 편집 버전을 바꾸지 않는다. 먼저 연결하거나 교체한 장소는 보존한다.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TripPlace p set p.googlePlaceId=:googlePlaceId where p.id=:id and p.googlePlaceId is null")
    int backfillGooglePlaceId(@Param("id") Long id, @Param("googlePlaceId") String googlePlaceId);

    // 자동 초안 목록(#204) — 이 사용자의 여행에 들어간 영상 장소들의 원본 영상 주소만. 예전엔 사용자의 영상·저장 장소
    // 전체를 엔티티로 읽은 뒤 걸렀다(쿼리 3번 + 큰 칸들).
    @Query("select distinct sp.processingJob.sourceUrl from TripPlace tp, SavedPlace sp "
            + "where tp.savedPlaceId = sp.id and tp.itinerary.trip.user = :user and sp.user = :user")
    List<String> findSourceUrlsInTripsOf(@Param("user") User user);

    // 사용자 ID만으로 읽는 조회 API용(ADR 0036).
    @Query("select distinct sp.processingJob.sourceUrl from TripPlace tp, SavedPlace sp "
            + "where tp.savedPlaceId = sp.id and tp.itinerary.trip.user.id = :userId and sp.user.id = :userId")
    List<String> findSourceUrlsInTripsOfUserId(@Param("userId") Long userId);
}

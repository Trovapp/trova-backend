package com.trova.backend.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.EntityGraph;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface TripRepository extends JpaRepository<Trip, Long> {
    // 트랜잭션 밖에서는 자동 커밋으로 읽는다(ADR 0076). 그래프로 멤버 확인에 필요한 값을 한 번에 채운다.
    @EntityGraph(attributePaths = {"user", "members.user"})
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    Optional<Trip> findById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Trip t where t.id=:id")
    Optional<Trip> lockById(Long id);

    /**
     * lockById와 같은 잠금(여행 행 하나)에 주인을 함께 읽는다(ADR 0082). lockById는 여행과 주인(EAGER)을 두 번에 읽었다.
     * 멤버까지 outer join으로 붙이면 Hibernate가 읽은 뒤 따로 잠그는 follow-on 잠금으로 바꿔(PostgreSQL에서도) 잠그기 전 값을
     * 읽게 되므로 붙이지 않는다. 주인은 inner join이라 PostgreSQL에서 "for no key update of t1_0" 한 문장이다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Trip t join fetch t.user where t.id = :id")
    Optional<Trip> lockWithOwner(@Param("id") Long id);

    /**
     * 쓰기용(ADR 0082): 여행과 주인, 멤버의 사용자 행까지 한 번에 읽는다. findById의 그래프("members.user")는 멤버의
     * user_id만 읽고 사용자 행은 join하지 않아, 고치는 사람이 멤버이면 기록을 남길 때 사용자 행을 한 번 더 읽었다.
     */
    @Query("select t from Trip t join fetch t.user left join fetch t.members m left join fetch m.user where t.id = :id")
    Optional<Trip> findWithMembers(@Param("id") Long id);

    /**
     * 여행 삭제용 잠금. PostgreSQL에서 PESSIMISTIC_WRITE(lockById)는 "for no key update"라서 편집이 변경 기록을 넣을 때
     * 외래 키 검사로 잡는 공유 잠금(FOR KEY SHARE)을 막지 못한다. 그러면 편집이 여행 행 공유 잠금을 쥔 채 여행 버전을
     * 올리려고 삭제를 기다리고, 삭제는 여행 행을 지우려고 편집을 기다려 교착이 났다(T103). "for update"는 그 공유 잠금과
     * 부딪히므로 삭제가 먼저 잡으면 편집은 처음부터 기다렸다가 지워진 여행을 보고 404가 된다.
     */
    @Query(value = "select id from trips where id = :id for update", nativeQuery = true)
    Optional<Long> lockForDelete(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Trip t where t.id=(select l.trip.id from TripShareLink l where l.token=:token and l.revokedAt is null)")
    Optional<Trip> lockForToken(String token);

    // 여행 상세(#476)는 멤버 조건과 버전을 함께 읽는다.
    @Query("select new com.trova.backend.repository.TripDetailHeader(t.id, t.title, t.startDate, t.endDate, t.version) "
            + "from Trip t where t.id = :id and exists (select 1 from t.members m where m.user.id = :userId)")
    Optional<TripDetailHeader> findDetailHeader(@Param("id") Long id, @Param("userId") Long userId);

    // 여행 상세(#476) — 빈 일차를 포함해 일차와 장소를 한 번에 읽는다. 정렬은 일차·방문 순서(이전 응답과 같음).
    @Query("select new com.trova.backend.repository.TripDetailRow("
            + "i.id, i.day, i.date, tp.id, tp.placeName, tp.region, tp.category, tp.latitude, tp.longitude, "
            + "tp.phone, tp.address, tp.visitOrder, tp.source, tp.googlePlaceId, "
            + "tp.visitStartTime, tp.visitEndTime, tp.arrivalTransportMode, tp.memo, tp.version, "
            + "tp.bookedAt, tp.bookedByUserId, booker.nickname) "
            + "from Itinerary i left join TripPlace tp on tp.itinerary = i "
            + "left join User booker on booker.id = tp.bookedByUserId "
            + "where i.trip.id = :tripId order by i.day, i.id, tp.visitOrder, tp.id")
    List<TripDetailRow> findDetailRows(@Param("tripId") Long tripId);


    @EntityGraph(attributePaths = {"user", "members.user"})
    @Query("""
            select t from Trip t where t.id = (
                select min(p.itinerary.trip.id) from TripPlace p
                where p.savedPlaceId in :savedPlaceIds and p.itinerary.trip.user.id = :ownerId)
            """)
    Optional<Trip> findOwnedTripForSavedPlaces(@Param("ownerId") Long ownerId,
                                              @Param("savedPlaceIds") List<Long> savedPlaceIds);

    List<Trip> findByUserOrderByCreatedAtDesc(User user);
    // 사용자 ID만으로 읽는 조회 API용(ADR 0036) — 사용자 행을 따로 읽지 않는다.
    // 여행 목록(#739): 엔터티 대신 응답에 쓰는 값만 멤버 한 명에 한 줄로 읽는다. 차례는 고치기 전 쿼리(select distinct를
    // PostgreSQL이 모든 열로 정렬)와 같게 여행 만든 시각·ID 내림차순, 그 안에서 멤버가 들어온 시각, 역할, 사용자 ID다.
    // 주인 ID는 trips.user_id 열이라 사용자 표를 다시 붙이지 않는다. 멤버가 한 명 이상인 여행만 나오므로 안쪽 조인이다.
    @ListQueryTimeout
    @Query("""
            select new com.trova.backend.repository.TripListRow(t.id, t.title, t.startDate, t.endDate, t.user.id,
                u.id, u.nickname, u.profileImageUrl, member.role)
            from Trip t join t.members member join member.user u
            where exists (select 1 from t.members m where m.user.id=:userId)
            order by t.createdAt desc, t.id desc, member.joinedAt, member.role, u.id
            """)
    List<TripListRow> findTripListRows(Long userId);
}

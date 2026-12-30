package com.trova.backend.service;

import com.trova.backend.config.RequestDbQueryMetrics;
import com.trova.backend.events.TripChangedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.event.TransactionalEventListener;
import com.trova.backend.entity.Trip;
import com.trova.backend.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Service
public class TripChanges {
    public static final String VERSION_HEADER = "X-Trip-Version";
    public static final String CONFLICT_TRIP = TripChanges.class.getName();
    private final JdbcTemplate jdbc;

    private final ApplicationEventPublisher publisher;
    public TripChanges(JdbcTemplate jdbc, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.publisher = publisher;
    }

    public static class VersionConflict extends RuntimeException {}

    public void checkVersion(Trip trip, long version) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            request.setAttribute(CONFLICT_TRIP, trip.getId());
            String expected = request.getHeader("If-Match");
            if (expected != null && !expected.equals("\"" + version + "\"")) {
                if (!expected.matches("\"[0-9]+\"")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                throw new VersionConflict();
            }
        }
    }

    // JPA가 flush/commit에서 할당한 버전만 보낸다. 204 응답도 같은 헤더를 사용한다.
    public void returnVersionAfterCommit(Trip trip) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return;
        HttpServletResponse response = attributes.getResponse();
        if (response == null) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                response.setHeader(VERSION_HEADER, Long.toString(trip.getVersion()));
            }
        });
    }

    public void record(Trip trip, User actor, String type, String summary) {
        record(trip, actor, type, summary, null);
    }

    /**
     * 예약 표시 변경. 실시간 알림에 바뀐 뒤의 표시(booking)를 함께 실어 앱이 다시 읽기 전에도 이름을 띄울 수 있게 한다.
     * 같은 요청에서 시간·메모도 바꿨으면 detailsChanged로 알려 기록 한 줄, 알림 하나로 남긴다.
     * 한 요청에서 record를 두 번 부르면 여행 버전은 한 번만 오르는데 알림이 두 개 나가 뒤 알림이 버려질 수 있다.
     */
    public void recordBooking(Trip trip, User actor, TripChangedEvent.Booking booking, boolean detailsChanged) {
        boolean booked = booking.bookedAt() != null;
        String summary;
        if (booked) {
            summary = detailsChanged ? "장소 정보를 바꾸고 예약했다고 표시했어요" : "장소를 예약했다고 표시했어요";
        } else {
            summary = detailsChanged ? "장소 정보를 바꾸고 예약 표시를 풀었어요" : "장소 예약 표시를 풀었어요";
        }
        record(trip, actor, booked ? TripChangedEvent.PLACE_BOOKED : TripChangedEvent.PLACE_UNBOOKED, summary, booking);
    }

    private void record(Trip trip, User actor, String type, String summary, TripChangedEvent.Booking booking) {
        trip.touch();
        returnVersionAfterCommit(trip);
        // 기록 넣기와 최근 100개만 남기기를 문장 하나로 보낸다(ADR 0082). 예전에는 insert 뒤 delete로 왕복이 둘이었다.
        // MERGE는 넣기 전 상태를 보므로 이전 기록은 최근 99개만 남기고 새 기록을 더해 100개다. 원천의 null 줄은 어떤 기록과도
        // 맞지 않아 새 기록을 한 번 넣는다. 지울 기록을 다른 요청이 먼저 지웠으면 PostgreSQL은 그 줄을 "맞지 않음"으로 다시 보는데,
        // 조건(s.id is null) 때문에 그 줄로는 아무것도 넣지 않는다.
        jdbc.update("""
                merge into trip_activity a
                using (select id from (select id from trip_activity where trip_id = ? order by id desc offset 99 rows) old
                       union all select cast(null as bigint)) s
                on a.id = s.id
                when matched then delete
                when not matched and s.id is null then
                    insert (trip_id, actor_id, type, summary, created_at)
                    values (?, ?, ?, ?, current_timestamp)
                """, trip.getId(), trip.getId(), actor.getId(), type, summary);
        RequestDbQueryMetrics.recordJdbcStatements(1);
        publisher.publishEvent(new Recorded(trip, actor.getId(), actor.getNickname(), type, summary, booking));
    }

    private record Deletion(TripChangedEvent event) {}

    public void recordDeletion(Trip trip, User owner) {
        var members = trip.getMembers().stream().map(m -> m.getUser()).filter(user -> !user.isSuspended())
                .map(User::getId).toList();
        publisher.publishEvent(new Deletion(new TripChangedEvent(trip.getId(), trip.getVersion() + 1,
                owner.getId(), owner.getNickname(), TripChangedEvent.TRIP_DELETED, "여행을 삭제했어요", members)));
    }

    @TransactionalEventListener
    public void deleted(Deletion deletion) {
        publisher.publishEvent(deletion.event());
    }

    record Recorded(Trip trip, long actorId, String actorName, String type, String summary,
                    TripChangedEvent.Booking booking) {}

    @TransactionalEventListener
    public void committed(Recorded change) {
        Trip trip = change.trip();
        publisher.publishEvent(new TripChangedEvent(trip.getId(), trip.getVersion(), change.actorId(),
                change.actorName(), change.type(), change.summary(), List.of(), change.booking()));
    }
}

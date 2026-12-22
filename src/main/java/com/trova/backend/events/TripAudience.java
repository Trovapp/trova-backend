package com.trova.backend.events;

import com.trova.backend.service.TripAccess;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class TripAudience {
    private final JdbcTemplate jdbc;
    TripAudience(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 지금 멤버(정지되지 않은 계정)이면 여행 버전, 아니면 다른 여행 API와 같은 403 TRIP_MEMBER_REQUIRED.
     * 표 발급(JSON)에는 code가 실린다. 스트림 GET은 JSON을 받는다고 밝힌 요청에만 본문이 실리고,
     * EventSource처럼 text/event-stream만 받는 요청은 본문 없는 403이다.
     */
    long version(long trip, long user) {
        return jdbc.queryForList("""
                select t.version from trips t join trip_members m on t.id=m.trip_id
                join users u on u.id=m.user_id
                where t.id=? and m.user_id=? and u.suspended_at is null
                """, Long.class, trip, user).stream().findFirst()
                .orElseThrow(() -> new TripAccess.Denied(TripAccess.MEMBER_REQUIRED));
    }

    record Snapshot(long version, List<Long> members) {
        boolean tripGone() { return version < 0; }
    }

    Snapshot snapshot(long trip) {
        return jdbc.query("""
                select t.version, u.id from trips t left join trip_members m on m.trip_id=t.id
                left join users u on u.id=m.user_id and u.suspended_at is null where t.id=?
                """, rows -> {
                    long version = -1;
                    var members = new ArrayList<Long>();
                    while (rows.next()) {
                        version = rows.getLong(1);
                        Long user = rows.getObject(2, Long.class);
                        if (user != null) members.add(user);
                    }
                    return new Snapshot(version, members);
                }, trip);
    }

    List<Long> members(long trip) {
        return snapshot(trip).members();
    }
}

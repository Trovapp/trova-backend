package com.trova.backend.events;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * booking: 예약 표시를 바꾼 변경(PLACE_BOOKED, PLACE_UNBOOKED)에만 붙는다. 다른 변경은 이 칸이 응답에 아예 없어 예전 모양 그대로다.
 * 모르는 칸은 무시한다. 배포 사이에 Kafka로 새 칸이 든 이벤트를 예전 서버가 받아도 버리지 않게 하려는 것이다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TripChangedEvent(long tripId, long version, long actorId, String actorName, String type, String summary,
                               @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Long> membersAtDeletion,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Booking booking) {
    public static final String TRIP_DELETED = "TRIP_DELETED";
    public static final String PLACE_BOOKED = "PLACE_BOOKED";
    public static final String PLACE_UNBOOKED = "PLACE_UNBOOKED";

    /**
     * 바뀐 뒤의 예약 표시. 풀었으면 bookedAt·bookedByUserId·bookedByName이 null이다.
     * bookedAt은 문자열("2026-12-21T10:00:00")이다. Kafka 쪽 Jackson 2에 시간 모듈이 없어 직접 바꾼다.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Booking(long tripPlaceId, String bookedAt, Long bookedByUserId, String bookedByName) {

        /**
         * 시각은 REST 응답과 같은 모양(초까지)으로 적는다. LocalDateTime.toString()은 초가 0이면 "10:00"처럼 초를 빼서
         * 같은 표시가 알림과 장소 응답에서 다른 글자가 됐다.
         */
        public static Booking of(long tripPlaceId, LocalDateTime bookedAt, Long bookedByUserId, String bookedByName) {
            return new Booking(tripPlaceId, bookedAt == null ? null : bookedAt.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                    bookedByUserId, bookedByName);
        }
    }

    public TripChangedEvent {
        membersAtDeletion = membersAtDeletion == null ? List.of() : List.copyOf(membersAtDeletion);
    }

    public TripChangedEvent(long tripId, long version, long actorId, String actorName, String type, String summary,
                            List<Long> membersAtDeletion) {
        this(tripId, version, actorId, actorName, type, summary, membersAtDeletion, null);
    }

    public TripChangedEvent(long tripId, long version, long actorId, String actorName, String type, String summary) {
        this(tripId, version, actorId, actorName, type, summary, List.of(), null);
    }

    boolean deleted() { return TRIP_DELETED.equals(type); }

    TripChangedEvent forClient() {
        return membersAtDeletion.isEmpty() ? this
                : new TripChangedEvent(tripId, version, actorId, actorName, type, summary, List.of(), booking);
    }
}

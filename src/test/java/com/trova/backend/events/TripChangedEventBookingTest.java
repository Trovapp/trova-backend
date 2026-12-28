package com.trova.backend.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 여행 실시간 알림의 예약 표시 칸(booking). Kafka 쪽은 Jackson 2 기본 설정으로 주고받는다. */
class TripChangedEventBookingTest {

    private final ObjectMapper kafkaJson = new ObjectMapper();

    @Test
    void 예약_변경_알림은_체크한_사람과_시각을_싣고_Kafka로_왕복해도_그대로다() throws Exception {
        TripChangedEvent event = new TripChangedEvent(7, 3, 4, "민지", TripChangedEvent.PLACE_BOOKED,
                "장소를 예약했다고 표시했어요", List.of(),
                new TripChangedEvent.Booking(11, "2026-12-21T10:00:00", 4L, "민지"));

        String json = kafkaJson.writeValueAsString(new KafkaTripEventBus.Envelope("a", event));

        assertThat(json).contains("\"booking\":{\"tripPlaceId\":11,\"bookedAt\":\"2026-12-21T10:00:00\","
                + "\"bookedByUserId\":4,\"bookedByName\":\"민지\"}");
        assertThat(kafkaJson.readValue(json, KafkaTripEventBus.Envelope.class).event()).isEqualTo(event);
    }

    @Test
    void 정각에_체크해도_알림의_시각은_장소_응답처럼_초까지_적는다() {
        TripChangedEvent.Booking booking = TripChangedEvent.Booking.of(11,
                java.time.LocalDateTime.of(2026, 12, 21, 10, 0, 0), 4L, "민지");

        assertThat(booking.bookedAt()).isEqualTo("2026-12-21T10:00:00");
        assertThat(TripChangedEvent.Booking.of(11, null, null, null).bookedAt()).isNull();
    }

    @Test
    void 예약과_무관한_알림에는_booking_칸이_없다() throws Exception {
        TripChangedEvent event = new TripChangedEvent(7, 3, 4, "민지", "PLACE_DETAILS", "장소 정보를 바꿨어요");

        assertThat(kafkaJson.writeValueAsString(event)).doesNotContain("booking");
    }

    @Test
    void 예전_서버가_보낸_알림도_읽고_모르는_칸은_무시한다() throws Exception {
        String old = "{\"origin\":\"a\",\"event\":{\"tripId\":7,\"version\":3,\"actorId\":4,\"actorName\":\"민지\","
                + "\"type\":\"PLACE_DETAILS\",\"summary\":\"장소 정보를 바꿨어요\",\"later\":1}}";

        TripChangedEvent event = kafkaJson.readValue(old, KafkaTripEventBus.Envelope.class).event();

        assertThat(event.booking()).isNull();
        assertThat(event.type()).isEqualTo("PLACE_DETAILS");
    }

    @Test
    void 삭제_알림을_앱에_보낼_때도_booking은_남긴다() {
        TripChangedEvent.Booking booking = new TripChangedEvent.Booking(11, null, null, null);
        TripChangedEvent event = new TripChangedEvent(7, 3, 4, "민지", TripChangedEvent.PLACE_UNBOOKED, "풀었어요",
                List.of(4L), booking);

        assertThat(event.forClient().booking()).isEqualTo(booking);
        assertThat(event.forClient().membersAtDeletion()).isEmpty();
    }
}

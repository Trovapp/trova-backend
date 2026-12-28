package com.trova.backend.service;

import com.trova.backend.entity.Trip;
import com.trova.backend.events.TripChangedEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TripChangesBookingTest {

    @Test
    void 커밋된_예약_변경은_여행_실시간_알림에_예약_표시를_싣는다() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        TripChanges changes = new TripChanges(mock(JdbcTemplate.class), publisher);
        Trip trip = mock(Trip.class);
        when(trip.getId()).thenReturn(7L);
        when(trip.getVersion()).thenReturn(5L);
        TripChangedEvent.Booking booking = new TripChangedEvent.Booking(11, "2026-12-21T10:00:00", 4L, "민지");

        changes.committed(new TripChanges.Recorded(trip, 4L, "민지", TripChangedEvent.PLACE_BOOKED, "예약", booking));

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(published.capture());
        TripChangedEvent event = (TripChangedEvent) published.getValue();
        assertThat(event.tripId()).isEqualTo(7L);
        assertThat(event.version()).isEqualTo(5L);
        assertThat(event.type()).isEqualTo("PLACE_BOOKED");
        assertThat(event.booking()).isEqualTo(booking);
    }
}

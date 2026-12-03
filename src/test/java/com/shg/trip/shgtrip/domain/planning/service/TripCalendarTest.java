package com.shg.trip.shgtrip.domain.planning.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class TripCalendarTest {

    @Test
    void missingOrMultiZoneCountryDoesNotImplyAnOffset() {
        assertThat(TripCalendar.zoneOf(null)).isNull();
        assertThat(TripCalendar.zoneOf("US")).isNull();
        assertThat(TripCalendar.atLocalMinute(LocalDate.of(2027, 1, 1), 540, null)).isNull();
        assertThat(TripCalendar.zoneOf(" jp ")).isEqualTo(ZoneId.of("Asia/Tokyo"));
        assertThat(TripCalendar.zoneOf("Korea")).isEqualTo(ZoneId.of("Asia/Seoul"));
    }

    @Test
    void wallTimeAfterSpringTransitionUsesTheNewOffsetWithoutShiftingTheScheduledHour() {
        var london = TripCalendar.zoneOf("GB");
        var date = LocalDate.of(2027, 3, 28);
        assertThat(TripCalendar.atLocalMinute(date, 90, london)).isNull();
        assertThat(TripCalendar.atLocalMinute(date, 150, london).toInstant())
                .isEqualTo(Instant.parse("2027-03-28T01:30:00Z"));
        assertThat(TripCalendar.atLocalMinute(LocalDate.of(2027, 10, 31), 90, london)).isNull();
    }

    @Test
    void afterMidnightIsResolvedOnTheNextLocalDate() {
        var london = TripCalendar.zoneOf("GB");
        var serviceDay = LocalDate.of(2027, 3, 27);
        assertThat(TripCalendar.atLocalMinute(serviceDay, 25 * 60 + 30, london)).isNull();
        assertThat(TripCalendar.atLocalMinute(serviceDay, 26 * 60 + 30, london).toInstant())
                .isEqualTo(Instant.parse("2027-03-28T01:30:00Z"));
    }

    @Test
    void durationAcrossTheDateLineUsesInstants() {
        var departure = TripCalendar.atLocalMinute(LocalDate.of(2027, 1, 2), 12 * 60, ZoneId.of("Pacific/Auckland"));
        var arrival = TripCalendar.atLocalMinute(LocalDate.of(2027, 1, 1), 23 * 60, ZoneId.of("Pacific/Honolulu"));
        assertThat(Duration.between(departure.toInstant(), arrival.toInstant())).isEqualTo(Duration.ofHours(10));
    }
}

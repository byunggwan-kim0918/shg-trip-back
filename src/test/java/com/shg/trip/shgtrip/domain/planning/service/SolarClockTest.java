package com.shg.trip.shgtrip.domain.planning.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class SolarClockTest {

    @Test
    @DisplayName("일몰 시각은 여름이 겨울보다 두 시간 넘게 늦다")
    void sunsetBySeason() {
        int summer = SolarClock.sunset(LocalDate.of(2027, 6, 21), 37.5665, 126.9780, "KR");
        int winter = SolarClock.sunset(LocalDate.of(2026, 12, 21), 37.5665, 126.9780, "KR");
        assertThat(summer).isBetween(19 * 60 + 50, 20 * 60 + 2);
        assertThat(winter).isBetween(17 * 60 + 10, 17 * 60 + 22);
    }

    @Test
    @DisplayName("해외는 그 나라 시각이다. 하노이 겨울 일몰은 현지 17시 20분 무렵이다")
    void sunsetInLocalTime() {
        int hanoi = SolarClock.sunset(LocalDate.of(2026, 12, 21), 21.0285, 105.8542, "VN");
        assertThat(hanoi).isBetween(17 * 60 + 10, 17 * 60 + 30);
    }

    @Test
    void explicitZoneUsesTheOffsetOnTheTravelDate() {
        var berlin = ZoneId.of("Europe/Berlin");
        var summer = LocalDate.of(2027, 6, 21);
        var winter = LocalDate.of(2027, 12, 21);

        assertThat(SolarClock.eventMinute(summer, 52.52, 13.405, berlin, false)
                - SolarClock.eventMinute(summer, 52.52, 13.405, ZoneOffset.UTC, false)).isEqualTo(120);
        assertThat(SolarClock.eventMinute(winter, 52.52, 13.405, berlin, false)
                - SolarClock.eventMinute(winter, 52.52, 13.405, ZoneOffset.UTC, false)).isEqualTo(60);
    }

    @Test
    void unknownZoneAndPolarDayDoNotInventAnEvent() {
        var summer = LocalDate.of(2027, 6, 21);
        assertThat(SolarClock.sunset(summer, 40.71, -74.00, "US")).isNull();
        assertThat(SolarClock.eventMinute(summer, 78.22, 15.65, ZoneId.of("Arctic/Longyearbyen"), false)).isNull();
    }

    @Test
    void localSunriseIsReturnedForTheRequestedDateAcrossTheDateLine() {
        assertThat(SolarClock.eventMinute(LocalDate.of(2027, 1, 2), -36.85, 174.76,
                ZoneId.of("Pacific/Auckland"), true)).isBetween(5 * 60 + 45, 6 * 60 + 20);
    }
}

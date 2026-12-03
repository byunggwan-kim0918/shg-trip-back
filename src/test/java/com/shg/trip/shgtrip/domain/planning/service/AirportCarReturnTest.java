package com.shg.trip.shgtrip.domain.planning.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class AirportCarReturnTest {
    private final LocalDate end = LocalDate.of(2027, 7, 9);

    @Test
    void reservesTimeForTheHandoffSeparatelyFromBoarding() {
        var handoff = AirportCarReturn.fromBooking("예약: 차량 반납 마감 14:30 (공항 영업소) / 기타: 마지막 날 반납", end);
        assertThat(handoff.by().toString()).isEqualTo("14:30");
        assertThat(handoff.approachDeadline(930)).isEqualTo(810);
        assertThat(handoff.approachDeadline(790)).isEqualTo(790);
        assertThat(handoff.tooShortForExtraVisits(570, 760, 70)).isTrue();
        assertThat(handoff.tooShortForExtraVisits(570, 1020, 70)).isFalse();
    }

    @Test
    void respectsDateAndScopeOfTheBooking() {
        assertThat(AirportCarReturn.fromBooking("예약: 공항 렌터카 반납 마감 2027-07-09 14:30", end)).isNotNull();
        assertThat(AirportCarReturn.fromBooking("예약: 공항 렌터카 반납 마감 2027-07-08 14:30", end)).isNull();
        assertThat(AirportCarReturn.fromBooking("예약: 공항 차량 반납 마감 14:30", end)).isNull();
        assertThat(AirportCarReturn.fromBooking("기타: 마지막 날 공항 차량 반납 마감 14:30", end)).isNull();
        assertThat(AirportCarReturn.fromBooking("예약: 공항 차량 반납 마감 10:30~14:30 / 기타: 마지막 날 반납", end)).isNull();
    }
}

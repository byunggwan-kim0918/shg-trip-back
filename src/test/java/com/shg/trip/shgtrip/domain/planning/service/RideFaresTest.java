package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.Fare;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RideFaresTest {

    private static final OffsetDateTime T = OffsetDateTime.parse("2026-12-05T10:00:00+09:00");
    private static final GeoPoint P = new GeoPoint(37.5, 127.0);

    private static RouteLeg ride(LegMode mode, Fare fare) {
        return new RouteLeg(mode, "a", "b", P, P, T, T.plusMinutes(10), 600, 3000, "1", "KTDB", false).withFare(fare);
    }

    private static RouteItinerary of(RouteLeg... legs) {
        return new RouteItinerary(T, T.plusMinutes(30), 1800, legs.length - 1, List.of(legs), List.of(),
                new RouteSource("otp-kr", RouteBasis.GTFS_SCHEDULE, false, "t", Instant.EPOCH, Instant.EPOCH));
    }

    private static Fare won(int amount, Fare.Kind kind, String source) {
        return new Fare(BigDecimal.valueOf(amount), "KRW", kind, source);
    }

    @Test
    void 탈_것마다_요금을_알면_합하고_가장_약한_근거를_쓴다() {
        TransportRoute.Fare f = TripRoutes.Session.rideFares(of(ride(LegMode.RAIL, won(23700, Fare.Kind.TICKET_OFFICIAL, "tago")),
                ride(LegMode.BUS, won(1500, Fare.Kind.TICKET_TABLE, "table"))), "otp-kr", "now", null);

        assertThat(f.amount()).isEqualByComparingTo("25200");
        assertThat(f.basis()).isEqualTo("OFFICIAL_TABLE");
        assertThat(f.source()).isEqualTo("tago+table");
        assertThat(f.excludes()).isEmpty();
    }

    @Test
    void 일부_탈_것만_요금을_알면_아는_금액을_쓰고_빠진_항목으로_적는다() {
        TransportRoute.Fare f = TripRoutes.Session.rideFares(of(ride(LegMode.BUS, won(1500, Fare.Kind.TICKET_TABLE, "t")),
                ride(LegMode.FERRY, null)), "otp-kr", "now", null);

        assertThat(f.amount()).isEqualByComparingTo("1500");
        assertThat(f.excludes()).containsExactly("UNPRICED_RIDE");
    }

    @Test
    void 요금을_아는_탈_것이_없거나_통화가_섞이면_모른다() {
        assertThat(TripRoutes.Session.rideFares(of(ride(LegMode.BUS, null)), "otp-kr", "now", null)).isNull();
        assertThat(TripRoutes.Session.rideFares(of(ride(LegMode.BUS, won(1500, Fare.Kind.TICKET, "g")),
                ride(LegMode.RAIL, new Fare(BigDecimal.TEN, "JPY", Fare.Kind.TICKET))), "otp", "now", null)).isNull();
    }
}

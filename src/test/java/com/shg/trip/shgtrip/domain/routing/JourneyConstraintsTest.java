package com.shg.trip.shgtrip.domain.routing;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

class JourneyConstraintsTest {
    private final OffsetDateTime start = OffsetDateTime.parse("2027-03-14T01:59:59-08:00");
    private final Instant now = start.minusDays(1).toInstant();

    private RouteItinerary journey(int terminal, Boolean bookable) {
        var ready = start.plusSeconds(1).withOffsetSameInstant(java.time.ZoneOffset.ofHours(-7));
        var walk = new RouteLeg(LegMode.WALK, null, null, null, null, start, ready, 1, 2, null, null, false);
        var flight = new RouteLeg(LegMode.AIR, null, null, null, null, ready.plusMinutes(60),
                ready.plusHours(12).withOffsetSameInstant(java.time.ZoneOffset.ofHours(9)), 39600, null, null,
                null, false, false, null, null, new BoardingConditions(BoardingConditions.Service.INTERNATIONAL_FLIGHT,
                terminal, 600, ready.plusSeconds(900).toInstant().toString(), true, null, true, null, true,
                bookable, null, ready.plusMinutes(5).toInstant().toString()));
        return new RouteItinerary(start, flight.arrival(), 43201, 0, List.of(walk, flight), List.of(), null);
    }

    @Test
    void 복합_경로의_순서와_대기를_보존하고_겹치는_편을_거절한다() {
        for (var modes : List.of(List.of(LegMode.WALK, LegMode.BUS, LegMode.SUBWAY, LegMode.WALK),
                List.of(LegMode.TAXI, LegMode.RAIL, LegMode.BUS),
                List.of(LegMode.CAR, LegMode.FERRY, LegMode.CAR),
                List.of(LegMode.WALK, LegMode.RAIL, LegMode.AIR, LegMode.TAXI),
                List.of(LegMode.AIR, LegMode.RAIL, LegMode.BUS, LegMode.FERRY))) {
            var legs = new java.util.ArrayList<RouteLeg>();
            var time = start;
            for (var mode : modes) {
                legs.add(new RouteLeg(mode, null, null, null, null, time, time.plusSeconds(60), 60, 10, null, null, false));
                time = time.plusSeconds(90);
            }
            var trip = new RouteItinerary(start, time.minusSeconds(30), modes.size() * 90 - 30,
                    RouteItinerary.transfersOf(legs), legs, List.of(), null);
            assertThat(JourneyConstraints.DEFAULT.accepts(trip, start.toInstant(), now)).isTrue();
            legs.set(1, legs.get(1).shifted(start.plusSeconds(59), start.plusSeconds(119)));
            var overlap = new RouteItinerary(start, trip.arrival(), trip.durationSeconds(), trip.transfers(), legs, List.of(), null);
            assertThat(JourneyConstraints.DEFAULT.accepts(overlap, start.toInstant(), now)).isFalse();
        }
    }

    @Test
    void 수속_마감_일초_초과와_예약_미확인은_통과시키지_않는다() {
        var rules = new JourneyConstraints(Set.of(), Set.of(), 2, 0, false, false, false, true, false);
        assertThat(rules.accepts(journey(300, true), start.toInstant(), now)).isTrue();
        assertThat(rules.accepts(journey(301, true), start.toInstant(), now)).isFalse();
        assertThat(rules.accepts(journey(300, null), start.toInstant(), now)).isFalse();
        assertThat(rules.accepts(journey(300, true), start.toInstant(), start.plusDays(1).toInstant())).isFalse();
        assertThat(new JourneyConstraints(Set.of(), Set.of(), 1, null, false, false, false, false, false)
                .accepts(journey(300, true), start.toInstant(), now)).isFalse();
        assertThat(new JourneyConstraints(Set.of(), Set.of(BoardingConditions.Service.INTERNATIONAL_FLIGHT),
                null, null, false, false, false, false, false).accepts(journey(300, true), start.toInstant(), now)).isFalse();
    }
}

package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AccessFaresTest {
    private static final Map<Long, VisitFacts> FACTS = Map.of(2L, facility("JPY"));

    private static VisitFacts facility(String currency) {
        return new VisitFacts(null, null, null, null, null, false, null, null, List.of(), List.of(),
                List.of(), null, List.of(), null, null, List.of(),
                new VisitFacts.AccessTicket(5L, 3L, "FERRY", BigDecimal.valueOf(1800), currency));
    }

    private static StepData stop(long id, String mode) {
        var place = new PlaceData("P" + id, null, "Restaurant", null, null, null, null, id, null);
        return new StepData((int) id, 1, "10:00", "11:00", place, List.of(), mode, 15, null,
                "WALK".equals(mode) ? BigDecimal.ZERO : BigDecimal.valueOf(1000), null, null);
    }

    @Test
    void oneExcursionOneTicketAndNewExcursionNewTicket() {
        var visit = stop(2, "BUS");
        var day = List.of(visit, stop(3, "WALK"), visit, stop(4, "BUS"), visit);
        var tickets = AccessFares.forTrip(day, FACTS, 2);
        assertThat(tickets).hasSize(2);
        assertThat(tickets.getFirst().fare().total()).isEqualByComparingTo("3600");
        var costs = TripBudget.costs(day, List.of(), null, tickets);
        assertThat(costs.transport()).isEqualByComparingTo("64480");
        assertThat(costs.confirmed()).isEqualByComparingTo("0");
    }

    @Test
    void paidRouteAndUncertainRemainderNeverAddAnotherRoundTrip() {
        var visit = stop(2, "FERRY");
        assertThat(AccessFares.forTrip(List.of(visit, stop(4, "FERRY")), FACTS, 2)).isEmpty();
        var partial = AccessFares.forTrip(List.of(visit, stop(4, "BUS")), FACTS, 2);
        assertThat(partial.getFirst().fare().totalWon()).isNull();
        var noRate = AccessFares.forTrip(List.of(stop(2, "BUS")), Map.of(2L, facility("XYZ")), 2);
        assertThat(noRate.getFirst().fare().totalWon()).isNull();
        assertThat(AccessFares.forTrip(List.of(stop(4, "BUS")), FACTS, 2)).isEmpty();
    }

    private static StepData routed(long id, String mode, String basis, List<String> excludes) {
        var step = stop(id, "BUS");
        var fare = TransportRoute.Fare.of(BigDecimal.valueOf(1000), "KRW", "PERSON", "PUBLIC_DATA",
                "provider", null, null, excludes);
        var leg = new TransportRoute.Leg(mode, null, null, null, null, null, null, 10);
        var route = new TransportRoute("ESTIMATED", basis, "FOUND", "local", null, null, id,
                null, null, 0, 0, List.of(leg), fare, null, null, null);
        return new StepData(1, 1, "10:00", "11:00", step.place(), List.of(), "BUS", 15,
                null, fare.totalWon(), null, null, route);
    }

    @Test
    void actualRoadAndPartiallyPricedTransitHaveDifferentTicketNeeds() {
        var road = List.of(routed(2, "CAR", "ROAD_NETWORK", List.of()), routed(4, "WALK", "ROAD_NETWORK", List.of()));
        assertThat(AccessFares.forTrip(road, FACTS, 2)).isEmpty();
        var partial = routed(2, "FERRY", "GTFS_SCHEDULE", List.of("UNPRICED_RIDE"));
        assertThat(AccessFares.forTrip(List.of(partial, stop(4, "BUS")), FACTS, 2)
                .getFirst().fare().totalWon()).isEqualByComparingTo("30240");
        var paid = List.of(routed(2, "FERRY", "GTFS_SCHEDULE", List.of()), routed(4, "FERRY", "GTFS_SCHEDULE", List.of()));
        assertThat(AccessFares.forTrip(paid, FACTS, 2)).isEmpty();
    }
}

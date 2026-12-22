package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RecheckCircuitTest {
    private static final LocalDate WEDNESDAY = LocalDate.of(2027, 5, 19);
    private static long nextId = 1;
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T00:00:00Z"), ZoneOffset.UTC);
    private final PlaceCandidate hotel = place("해운대 호텔", "Travel and Transportation > Lodging > Hotel", null,
            35.1587, 129.1604, null);
    private final PlaceCandidate museum = place("부산시립미술관", "Arts and Entertainment > Museum", "SIGHT",
            35.1667, 129.1374, null);
    private static PlaceCandidate place(String name, String category, String role, double lat, double lng,
                                        String hours) {
        return new PlaceCandidate(1, nextId++, name, null, category, List.of(), "Busan", "KR",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, hours, null, null, false,
                null, null, null, null, role, null, false, null, null, null, null);
    }

    private DayBuilder.Frame frame() {
        return frame(2, WEDNESDAY);
    }

    private DayBuilder.Frame frame(int day, LocalDate date) {
        return new DayBuilder.Frame(day, date, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15, hotel, null,
                null, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0, null, "KR", 0);
    }
    private static DayBuilder.Stop sight(PlaceCandidate p) {
        return new DayBuilder.Stop(p, "sight", "morning", List.of(), true);
    }

    private static StepData stepOf(DayBuilder.Built built, PlaceCandidate p) {
        return built.steps().stream().filter(s -> s.place().name().equals(p.name())).findFirst().orElseThrow();
    }
    private static RouteResult walk(RouteQuery q, int minutes) {
        OffsetDateTime at = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(), at, at.plusMinutes(minutes),
                minutes * 60, 900, null, null, false);
        return RouteResult.found("valhalla", List.of(new RouteItinerary(at, at.plusMinutes(minutes), minutes * 60, 0,
                List.of(leg), List.of(), new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null, null))));
    }

    private static final String SHAPE = "wf`abA_lijuF?n|k@_vJ?";
    @Test void rejectedBeforeDispatch() throws Exception { check(true); }
    @Test void failedAfterDispatch() throws Exception { check(false); }

    private void check(boolean reject) throws Exception {
        var near = place("가상 전시관", "Arts and Entertainment > Museum", "SIGHT", 35.1607, 129.1604, null);
        var f = frame();
        var draft = DayBuilder.build(f, List.of(sight(near), sight(museum)));
        var physical = new CopyOnWriteArrayList<RouteQuery>();
        var logical = new CopyOnWriteArrayList<RouteQuery>();
        var answers = new CopyOnWriteArrayList<RouteResult>();
        var probes = new CopyOnWriteArrayList<RouteResult>();
        var settings = new RoutingProperties.ProviderSettings("test", true, 1, null, null,
                Set.of(TravelMode.WALK, TravelMode.TRANSIT), List.of(new RoutingProperties.Area(34,128,36,130)),
                List.of(), null, 0, 0, null, null, null, false, "OSM", "Asia/Seoul", 0, false,
                Set.of(), Set.of(), 0, 0, true, false, List.of(), Set.of(), null);
        var provider = new RouteProvider() {
            public String id() { return "valhalla"; }
            public String dataVersion() { return "v233"; }
            public boolean bypassRouteCache() { return true; }
            public RoutingProperties.ProviderSettings settings() { return settings; }
            public RouteResult route(RouteQuery q) {
                physical.add(q);
                if (q.mode() == TravelMode.WALK) return walk(q, 14);
                if (q.departAt().toLocalDate().equals(WEDNESDAY.plusDays(1))
                        || q.departAt().toLocalTime().toSecondOfDay()/60 != draft.hops().get(1).departMin())
                    throw new IllegalStateException("temporary provider outage");
                var at = q.departAt().toOffsetDateTime();
                var leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(), at,
                        at.plusMinutes(35), 2100, 2770, null, null, false, false, null, null, null, SHAPE);
                var src = new RouteSource(id(), RouteBasis.ROAD_NETWORK, false, "OSM", null, null);
                return RouteResult.found(id(), List.of(new RouteItinerary(at, at.plusMinutes(35),
                        2100, 0, List.of(leg), List.of(), src)));
            }
        };
        var registry = org.springframework.beans.BeanUtils.instantiateClass(
                RouteProviderRegistry.class.getDeclaredConstructor(List.class), List.of(provider));
        var props = new RoutingProperties(true, 6, Map.of(), null, null, null, null, null, false,
                1, Duration.ofMinutes(1), null);
        var meters = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class);
        var engine = new RouteEngine(registry, new RouteCache(null, new com.fasterxml.jackson.databind.ObjectMapper()),
                new ProviderCallBudget(null, clock), props, meters, clock, List.of()) {
            @Override public RouteResult route(RouteQuery q, CallAllowance cap) {
                if (q.mode() == TravelMode.TRANSIT) {
                    logical.add(q);
                    if (reject && logical.size() == 2) {
                        // Open the real breaker via a separately counted next-day request.
                        probes.add(super.route(new RouteQuery(q.origin(), q.destination(),
                                q.departAt().plusDays(1), q.mode()), CallAllowance.unlimited()));
                    }
                }
                var result = super.route(q, cap);
                if (q.mode() == TravelMode.TRANSIT) answers.add(result);
                return result;
            }
        };
        var routes = new TripRoutes(engine, clock);
        try {
            var built = routes.session("KR").route(f, draft).built();
            var s = stepOf(built, museum);
            var r = s.transportationRoute();
            var sent = physical.stream().filter(q -> q.mode() == TravelMode.TRANSIT
                    && q.departAt().toLocalDate().equals(WEDNESDAY)).toList();
            System.out.printf("reject=%s times=%s physical=%d transitToday=%d probes=%d results=%s final=%s/%s min=%s km=%s start=%s note=%s shape=%s%n",
                    reject, logical.stream().map(RouteQuery::departAt).toList(), physical.size(), sent.size(),
                    probes.size(), answers.stream().map(RouteResult::attempts).toList(), s.transportationMode(),
                    r.status(), s.transportationDuration(), s.transportationDistance(), s.startTime(), r.note(),
                    !r.legs().isEmpty() && SHAPE.equals(r.legs().getFirst().polyline6()));
            assertThat(logical).hasSize(2);
            assertThat(logical.getLast().departAt()).isAfter(logical.getFirst().departAt());
            assertThat(answers).hasSize(2);
            assertThat(answers.getFirst().status()).isEqualTo(RouteStatus.FOUND);
            assertThat(answers.getFirst().itineraries().getFirst().legs().getFirst().polyline6()).isEqualTo(SHAPE);
            assertThat(answers.getLast().providerId()).isEqualTo(provider.id());
            assertThat(answers.getLast().status()).isEqualTo(RouteStatus.UNAVAILABLE);
            assertThat(answers.getLast().reason()).isEqualTo(reject ? "circuit open" : "provider error IllegalStateException");
            assertThat(physical).hasSize(3);
            assertThat(physical.stream().filter(q -> q.mode() == TravelMode.WALK)).hasSize(1);
            assertThat(probes).hasSize(reject ? 1 : 0);
            if (reject) assertThat(probes.getFirst().reason()).isEqualTo("provider error IllegalStateException");
            assertThat(sent).extracting(RouteQuery::departAt).containsExactlyElementsOf(
                    logical.stream().limit(reject ? 1 : 2).map(RouteQuery::departAt).toList());
            if (reject) {
                assertThat(s.transportationMode()).as("no retry dispatched").isEqualTo("BUS");
                assertThat(r.status()).isEqualTo("UNAVAILABLE");
            } else {
                assertThat(s.transportationMode()).isEqualTo("WALK");
                assertThat(r.status()).isEqualTo("FOUND");
                assertThat(s.transportationDuration()).isEqualTo(35);
                assertThat(s.transportationDistance()).isEqualByComparingTo("2.77");
                assertThat(s.startTime()).isEqualTo("11:19");
                assertThat(r.legs().getFirst().polyline6()).isEqualTo(SHAPE);
                assertThat(r.departAt()).isEqualTo(logical.getLast().departAt().toOffsetDateTime().toString());
            }
        } finally { routes.close(); }
    }
}

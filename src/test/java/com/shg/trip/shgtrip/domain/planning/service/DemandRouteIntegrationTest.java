package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.routing.ProviderCallBudget;
import com.shg.trip.shgtrip.domain.routing.RouteCache;
import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RouteProviderRegistry;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import com.shg.trip.shgtrip.domain.routing.RoutingProperties;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@Tag("integration")
@EnabledIfEnvironmentVariable(named = "PHASE6_REGION", matches = "kr|jp-kanto")
class DemandRouteIntegrationTest {
    private final boolean kr = "kr".equals(System.getenv("PHASE6_REGION"));
    private final String country = kr ? "KR" : "JP";
    private final LocalDate day = LocalDate.parse(System.getenv().getOrDefault("PHASE6_DAY", "2026-12-04"));
    private final PlaceCandidate hotel = kr ? place(1, "서울역", 37.5547, 126.9707) : place(1, "신주쿠역", 35.6896, 139.7006);
    private final PlaceCandidate sight = kr ? place(2, "강남역", 37.4979, 127.0276) : place(2, "도쿄역", 35.6812, 139.7671);
    private TripRoutes routes;

    private PlaceCandidate place(long id, String name, double lat, double lon) {
        return new PlaceCandidate(1, id, name, null, id == 1 ? "Travel and Transportation > Lodging > Hotel"
                : "Arts and Entertainment > Museum", List.of(), kr ? "Seoul" : "Tokyo", country,
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lon), null, null, 0.0, null, null, null, null, false,
                null, null, null, null, id == 1 ? null : "SIGHT", null, false, null, null, null, null);
    }

    private RoutingProperties.ProviderSettings settings(boolean rail) {
        int port = rail ? Integer.parseInt(System.getenv().getOrDefault("PHASE6_OTP_PORT", "18087"))
                : Integer.parseInt(System.getenv().getOrDefault("PHASE6_VALHALLA_PORT", "8002"));
        return new RoutingProperties.ProviderSettings(rail ? "otp" : "valhalla", true, 1,
                "http://127.0.0.1:" + port, null, rail ? Set.of(TravelMode.TRANSIT) : Set.of(TravelMode.CAR, TravelMode.WALK),
                List.of(new RoutingProperties.Area(30, 120, 45, 145)), null, Duration.ofSeconds(10), 0, 0,
                Duration.ofHours(1), Duration.ofMinutes(30), Duration.ofMinutes(10), false, "local",
                kr ? "Asia/Seoul" : "Asia/Tokyo", rail ? 2000 : 0, false, null, Set.of("KTDB"), 10, 0,
                true, false, null, Set.of("kr-ktdb"), rail ? "feeds-coverage.json" : null);
    }

    @BeforeEach
    void startRoutes() {
        var clock = Clock.systemUTC();
        var props = new RoutingProperties(true, 4, Map.of("otp-" + System.getenv("PHASE6_REGION"), settings(true),
                "valhalla", settings(false)), null, null, null, null, null, false, null, null, System.getenv("PHASE6_COVERAGE"));
        var registry = new RouteProviderRegistry(props, new RoutingHttp(), new ObjectMapper().findAndRegisterModules(),
                clock, System.getenv("PHASE6_TILES"));
        var engine = new RouteEngine(registry, mock(RouteCache.class), new ProviderCallBudget(null, clock), props,
                new DefaultListableBeanFactory().getBeanProvider(MeterRegistry.class), clock, List.of());
        routes = new TripRoutes(engine, clock);
    }

    @AfterEach
    void closeRoutes() {
        if (routes != null) routes.close();
    }

    @Test
    void 대중교통_경로를_하루_배치에_기록한다() {
        var frame = new DayBuilder.Frame(2, day, 10 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, null, false, false, null, false, "transit", List.of(), List.of(),
                Integer.MAX_VALUE, 1.0, null, country, 0);
        var stops = List.of(new DayBuilder.Stop(sight, "sight", "morning", List.of(), true));
        long started = System.nanoTime();
        var initial = DayBuilder.build(frame, stops);
        var built = routes.session(country).route(frame, initial, stops).built();
        var step = built.steps().stream().filter(s -> s.place().name().equals(sight.name())).findFirst().orElseThrow();
        var route = step.transportationRoute();
        System.out.printf("dayMs=%d estimateMin=%s routedMin=%s status=%s basis=%s%n", (System.nanoTime() - started) / 1000000,
                initial.steps().stream().filter(s -> s.place().name().equals(sight.name())).findFirst().orElseThrow()
                        .transportationDuration(), step.transportationDuration(), route.status(), route.basis());
        assertThat(route.status()).isEqualTo("FOUND");
        assertThat(route.provider()).startsWith("otp-");
        assertThat(route.dataVersion()).isNotBlank();
    }

    @Test
    void 대중교통_편집의_그래프_판을_기록한다() {
        assertThat(edit("BUS")).isNotBlank();
    }

    @Test
    void 자동차와_도보_편집에_도로_타일_판을_기록한다() {
        for (String mode : List.of("CAR", "WALK")) {
            assertThat(edit(mode)).isNotBlank().isEqualTo(System.getenv("PHASE6_TILES"));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PHASE6_REGION", matches = "kr")
    void 서울_이틀_일정과_둘째_날_편집에_도로망을_적용한다() {
        var palace = place(3, "경복궁", 37.5796, 126.9770);
        var museum = place(1653209, "국립중앙박물관", 37.5241, 126.9804);
        LocalDate first = LocalDate.of(2027, 5, 13);
        var reservation = new VisitReservation(museum.placeId(), museum.name(), first.plusDays(1),
                LocalTime.of(14, 20), null, 100);
        var session = routes.session(country, BigDecimal.valueOf(650000), 3, 1);
        long started = System.nanoTime();
        for (var destination : List.of(palace, museum)) {
            boolean reserved = destination.equals(museum);
            LocalDate date = reserved ? reservation.date() : first;
            var frame = new DayBuilder.Frame(reserved ? 2 : 1, date, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30,
                    5 * 60 + 15, hotel, null, hotel, false, false, null, true, "car", List.of(), List.of(),
                    Integer.MAX_VALUE, 1.0, null, country, 0);
            var stops = List.of(new DayBuilder.Stop(destination, "sight", reserved ? "afternoon" : "morning",
                    List.of(), true, null, null, reserved ? reservation : null));
            var built = session.route(frame, DayBuilder.build(frame, stops), stops).built();
            var step = built.steps().stream().filter(s -> s.place().name().equals(destination.name())).findFirst().orElseThrow();
            assertThat(built.steps().getLast().place().name()).isEqualTo(hotel.name());
            assertThat(step.transportationRoute().status()).isEqualTo("FOUND");
            assertThat(step.transportationRoute().dataVersion()).isEqualTo(System.getenv("PHASE6_TILES"));
            if (reserved) {
                assertThat(reservation.permits(LocalTime.parse(step.startTime()), LocalTime.parse(step.endTime()))).isTrue();
            }
        }
        System.out.printf("twoDayMs=%d%n", (System.nanoTime() - started) / 1000000);

        started = System.nanoTime();
        var estimate = new GeoUtils.TransportLeg("CAR", 20, BigDecimal.ONE, null);
        var edited = routes.editSession(country).between(reservation.date(), "13:00", hotel, museum, estimate, "CAR");
        System.out.printf("secondDayEditMs=%d status=%s%n", (System.nanoTime() - started) / 1000000, edited.route().status());
        assertThat(edited.route().status()).isEqualTo("FOUND");
        assertThat(edited.route().dataVersion()).isEqualTo(System.getenv("PHASE6_TILES"));
        assertThat(edited.route().departAt()).startsWith(reservation.date() + "T13:00");
        assertThat(LocalTime.of(13, 0).plusMinutes(edited.durationMin())).isBefore(reservation.earliestStart());
    }

    private String edit(String mode) {
        long started = System.nanoTime();
        var estimate = new GeoUtils.TransportLeg(mode, 20, BigDecimal.ONE, null);
        var route = routes.editSession(country).between(day, "10:10", hotel, sight, estimate, mode).route();
        System.out.printf("edit=%s ms=%d status=%s basis=%s%n", mode, (System.nanoTime() - started) / 1000000,
                route.status(), route.basis());
        assertThat(route.status()).isEqualTo("FOUND");
        return route.dataVersion();
    }
}

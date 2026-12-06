package com.shg.trip.shgtrip.domain.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.repository.ItineraryRepository;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.*;
import com.shg.trip.shgtrip.domain.user.entity.User;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
@SpringBootTest
@ActiveProfiles({"test", "routing-road"})
@EnabledIfEnvironmentVariable(named = "PHASE6_LOCAL_STACK", matches = "true")
class LocalRoadStackIntegrationTest {
    @MockitoBean S3Client s3;
    @Autowired TripRoutes routes;
    @Autowired RouteEngine engine;
    @Autowired JdbcTemplate db;
    @Autowired PlaceRepository places;
    @Autowired UserRepository users;
    @Autowired ItineraryRepository trips;
    @Autowired ObjectMapper mapper;

    @Test
    @Transactional
    void 격리된_빈_캐시에서_두_권역과_일정_저장을_검사한다() throws Exception {
        var plan = mapper.readTree(Path.of(System.getenv("PHASE6_DRAFT")).toFile()).required("plan");
        var first = plan.required("wants").get(0).required("place").asText();
        var second = plan.required("wants").get(1).required("place").asText();
        assertThat(first).isEqualTo("도톤보리");
        assertThat(second).isEqualTo("유니버설 스튜디오 재팬");
        long from = insert(first, 34.6687, 135.5013);
        long to = insert(second, 34.6654, 135.4323);
        long user = users.save(User.builder().email("phase6-cli@invalid").build()).getId();
        var date = LocalDate.of(2027, 5, 13);
        long trip = trips.save(Itinerary.builder().title("교통 검증").destination("오사카").userId(user)
                .startDate(date).endDate(date.plusDays(1)).build()).getId();
        for (int i = 0; i < 10; i++) search(first, from, "baseline");
        var query = new RouteQuery(new GeoPoint(34.6687, 135.5013), new GeoPoint(34.6654, 135.4323),
                ZonedDateTime.parse("2027-05-13T09:00+09:00[Asia/Tokyo]"), TravelMode.CAR);
        var seoul = CompletableFuture.runAsync(() -> new DemandRouteIntegrationTest().verifySeoul(routes));
        for (int i = 0; i < 10; i++) {
            var q = new RouteQuery(query.origin(), query.destination(), query.departAt().plusDays(i), query.mode());
            long start = System.nanoTime();
            var future = CompletableFuture.supplyAsync(() -> engine.route(q));
            search(first, from, "concurrent");
            var r = future.get();
            System.out.printf("newMs=%.3f status=%s%n", ms(start), r.status());
            assertThat(r.status()).as("%s", r.reason()).isEqualTo(RouteStatus.FOUND);
            assertThat(r.attempts().getFirst().fromCache()).isFalse();
            start = System.nanoTime();
            assertThat(engine.route(q).attempts().getFirst().fromCache()).isTrue();
            System.out.printf("cachedMs=%.3f%n", ms(start));
        }
        seoul.get();
        var origin = places.findById(from).orElseThrow();
        var destination = places.findById(to).orElseThrow();
        var leg = routes.editSession("JP").between(date, "09:00", origin, destination,
                new com.shg.trip.shgtrip.global.util.GeoUtils.TransportLeg("CAR", 20, java.math.BigDecimal.ONE, null), "CAR");
        assertThat(leg.route().status()).isEqualTo("FOUND");
        long start = System.nanoTime();
        db.update("""
                INSERT INTO itinerary_steps(itinerary_id, step_order, day_number, start_time, end_time, place_id,
                transportation_route) VALUES (?, 1, 1, '10:00', '11:00', ?, CAST(? AS jsonb))
                """, trip, to, leg.route().toJson());
        var stored = TransportRoute.fromJson(db.queryForObject(
                "SELECT transportation_route::text FROM itinerary_steps WHERE itinerary_id=?", String.class, trip));
        assertThat(stored.dataVersion()).isEqualTo(System.getenv("PHASE6_TILES"));
        assertThat(stored.legs().getFirst().durationSeconds()).isPositive();
        assertThat(stored.legs().getFirst().realtime()).isFalse();
        assertThat(stored.fromPlaceId()).isEqualTo(from);
        assertThat(stored.toPlaceId()).isEqualTo(to);
        System.out.printf("writeReadMs=%.3f%n", ms(start));
    }

    private long insert(String name, double lat, double lon) {
        return db.queryForObject("""
                INSERT INTO places(name,address,latitude,longitude,category,region,country,active)
                VALUES (?,?,?,?, 'Arts and Entertainment','Osaka','JP',true) RETURNING id
                """, Long.class, name, name, lat, lon);
    }

    private void search(String name, long id, String phase) {
        long start = System.nanoTime();
        var matches = places.findActiveByNameLikeNearest(name, name, 34.67, 135.50, PageRequest.of(0, 5));
        System.out.printf("%sSearchMs=%.3f%n", phase, ms(start));
        assertThat(matches.getFirst().getId()).isEqualTo(id);
    }

    private static double ms(long start) {
        return (System.nanoTime() - start) / 1e6;
    }
}

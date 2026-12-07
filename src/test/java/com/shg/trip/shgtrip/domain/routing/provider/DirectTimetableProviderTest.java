package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.HexFormat;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DirectTimetableProviderTest {
    @TempDir Path dir;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {109, 1100})
    void 야간_운행일과_승강장과_초를_맞추고_만료된_판을_거절한다(int type) throws Exception {
        var start = ZonedDateTime.parse("2027-01-03T00:03:12+09:00[Asia/Tokyo]");
        byte[] bytes = """
                {"feed":"test","sha256":"%s","attribution":"fixture","serviceDate":"2027-01-02","zone":"Asia/Tokyo",
                "stops":{"a":{"lat":35.6,"lng":139.6},"b":{"lat":35.7,"lng":139.7}},
                "services":[{"origin":"a","destination":"b","trip":"ride","route":"line","type":%d,
                "start":%d,"end":%d,"accessible":null}]}
                """.formatted("b".repeat(64), type, start.toEpochSecond(), start.toEpochSecond()+61).getBytes();
        var file = dir.resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) + ".json");
        Files.write(file, bytes);
        var settings = mock(RoutingProperties.ProviderSettings.class);
        when(settings.baseUrl()).thenReturn(file.toUri().toString());
        when(settings.commercialUse()).thenReturn(true);
        when(settings.modes()).thenReturn(Set.of(TravelMode.TRANSIT));
        when(settings.cacheTtl()).thenReturn(Duration.ofHours(1));
        var mapper = new ObjectMapper().findAndRegisterModules();
        var provider = new DirectTimetableProvider("test", settings, mapper, Clock.fixed(start.minusHours(1).toInstant(), ZoneOffset.UTC));
        var q = query(start, false);
        var result = provider.route(q);
        assertThat(result.status()).isEqualTo(RouteStatus.FOUND);
        var leg = result.earliestArrival().orElseThrow().legs().getFirst();
        assertThat(leg.boarding().serviceDate()).isEqualTo("2027-01-02");
        assertThat(leg.mode()).isEqualTo(type == 1100 ? LegMode.AIR : LegMode.RAIL);
        assertThat(leg.fare()).isNull();
        assertThat(leg.durationSeconds()).isEqualTo(61);
        assertThat(provider.route(query(start.plusSeconds(1), false)).status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(provider.route(query(start.plusSeconds(60), true)).status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(provider.route(query(start.plusSeconds(61), true)).status()).isEqualTo(RouteStatus.FOUND);
        var expired = new DirectTimetableProvider("test", settings, mapper, Clock.fixed(start.plusDays(1).toInstant(), ZoneOffset.UTC));
        assertThat(expired.route(q).status()).isEqualTo(RouteStatus.NOT_COVERED);
        Files.writeString(file, "{}");
        assertThatThrownBy(() -> new DirectTimetableProvider("test", settings, mapper, Clock.systemUTC()))
                .hasMessageContaining("digest");
    }

    @Test
    void 여러_운행일의_공식_직통편을_읽고_수집판이_만료되면_제외한다() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var departure = ZonedDateTime.parse("2026-12-09T12:34:00+09:00[Asia/Seoul]");
        String template = """
                {"feed":"tago-air-gimpo-jeju","sha256":"%s","attribution":"TAGO","serviceDate":"%s","zone":"Asia/Seoul",
                "basis":"OFFICIAL_SCHEDULE","capturedAt":"2026-12-08T15:00:00Z","validUntil":"%s","stopNames":{"a":"김포","b":"제주"},
                "stops":{"a":{"lat":35.6,"lng":139.6},"b":{"lat":35.7,"lng":139.7}},
                "services":[{"origin":"a","destination":"b","trip":"ride","route":"line","type":1100,
                "start":%d,"end":%d,"serviceNumber":"OZ8911","service":"DOMESTIC_FLIGHT"}]}
                """;
        var endOfSnapshot = departure.minusHours(2).toInstant();
        var editions = mapper.createArrayNode();
        for (int days = 0; days < 2; days++) {
            var date = departure.plusDays(days);
            editions.add(mapper.readTree(template.formatted("a".repeat(64), date.toLocalDate(), endOfSnapshot,
                    date.toEpochSecond(), date.plusHours(1).toEpochSecond())));
        }
        byte[] bytes = mapper.writeValueAsBytes(editions);
        var file = dir.resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) + ".json");
        Files.write(file, bytes);
        var settings = mock(RoutingProperties.ProviderSettings.class);
        when(settings.baseUrl()).thenReturn(file.toUri().toString());
        when(settings.commercialUse()).thenReturn(true);
        when(settings.modes()).thenReturn(Set.of(TravelMode.TRANSIT));
        when(settings.cacheTtl()).thenReturn(Duration.ofHours(1));
        var provider = new DirectTimetableProvider("direct", settings, mapper,
                Clock.fixed(endOfSnapshot.minusSeconds(10), ZoneOffset.UTC));
        var base = query(departure, false);
        var day = departure.plusDays(1);
        var pair = new RouteQuery.StopPair("tago-air-gimpo-jeju", "a", "b", day.toLocalDate());
        var explicit = new RouteQuery(base.origin(), base.destination(), day, TravelMode.TRANSIT,
                false, base.constraints(), pair);
        var best = provider.route(explicit).earliestArrival().orElseThrow();
        var leg = best.legs().getFirst();
        assertThat(leg.departure().toInstant()).isEqualTo(day.toInstant());
        assertThat(best.source().basis()).isEqualTo(RouteBasis.OFFICIAL_SCHEDULE);
        assertThat(best.source().expiresAt()).isEqualTo(endOfSnapshot);
        assertThat(best.source().observedAt()).isEqualTo(Instant.parse("2026-12-08T15:00:00Z"));
        assertThat(leg.boarding().trainNumber()).isEqualTo("OZ8911");
        assertThat(leg.fromName()).isEqualTo("김포");
        assertThat(leg.fare()).isNull();
        assertThat(leg.conditions().service()).isEqualTo(BoardingConditions.Service.DOMESTIC_FLIGHT);
        assertThat(leg.conditions().bookable()).isNull();
        assertThat(provider.route(new RouteQuery(base.origin(), base.destination(), day, TravelMode.TRANSIT)).status())
                .isEqualTo(RouteStatus.NOT_COVERED);
        var expired = new DirectTimetableProvider("direct", settings, mapper, Clock.fixed(endOfSnapshot, ZoneOffset.UTC));
        assertThat(expired.route(explicit).status()).isEqualTo(RouteStatus.NOT_COVERED);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "DIRECT_CAPTURE_BUNDLE", matches = ".+")
    void 공식_응답_묶음의_편명과_시각과_운임_유형을_조회한다() throws Exception {
        var file = Path.of(System.getenv("DIRECT_CAPTURE_BUNDLE"));
        var mapper = new ObjectMapper().findAndRegisterModules();
        var editions = mapper.readTree(file.toFile());
        var clock = Clock.fixed(Instant.parse("2026-12-06T22:30:00Z"), ZoneOffset.UTC);
        var settings = mock(RoutingProperties.ProviderSettings.class);
        when(settings.baseUrl()).thenReturn(file.toUri().toString());
        when(settings.commercialUse()).thenReturn(true);
        when(settings.modes()).thenReturn(Set.of(TravelMode.TRANSIT));
        when(settings.cacheTtl()).thenReturn(Duration.ofHours(1));
        var provider = new DirectTimetableProvider("direct", settings, mapper, clock);
        var modes = new java.util.HashSet<BoardingConditions.Service>();
        int checked = 0;
        for (var edition : editions) {
            var serviceDate = LocalDate.parse(edition.get("serviceDate").asText());
            var feed = edition.get("feed").asText();
            var services = edition.get("services");
            var candidate = java.util.stream.StreamSupport.stream(services.spliterator(), false)
                    .filter(s -> s.get("start").asLong() > clock.instant().getEpochSecond())
                    .min(java.util.Comparator.comparingLong(s -> s.get("start").asLong())).orElseThrow();
            var from = candidate.get("origin").asText();
            var to = candidate.get("destination").asText();
            var start = Instant.ofEpochSecond(candidate.get("start").asLong()).atZone(ZoneId.of(edition.get("zone").asText()));
            var q = new RouteQuery(mapper.treeToValue(edition.get("stops").get(from), GeoPoint.class),
                    mapper.treeToValue(edition.get("stops").get(to), GeoPoint.class), start,
                    TravelMode.TRANSIT, false, query(start, false).constraints(), new RouteQuery.StopPair(feed, from, to, serviceDate));
            var route = provider.route(q).earliestArrival().orElseThrow();
            var leg = route.legs().getFirst();
            var expected = java.util.stream.StreamSupport.stream(services.spliterator(), false)
                    .filter(s -> leg.boarding().tripId().equals(feed + ":" + s.get("trip").asText())
                            && from.equals(s.get("origin").asText()) && to.equals(s.get("destination").asText())
                            && s.get("start").asLong() == leg.departure().toEpochSecond()
                            && s.get("end").asLong() == leg.arrival().toEpochSecond()).findAny().orElseThrow();
            assertThat(leg.boarding().serviceDate()).isEqualTo(serviceDate.toString());
            assertThat(leg.boarding().trainNumber()).isEqualTo(expected.path("serviceNumber").asText(null));
            assertThat(leg.fare()).isEqualTo(expected.has("fare") ? mapper.treeToValue(expected.get("fare"), Fare.class) : null);
            assertThat(leg.conditions().bookable()).isNull();
            if (leg.conditions().service() != null) modes.add(leg.conditions().service());
            checked++;
        }
        assertThat(checked).isEqualTo(7);
        assertThat(modes).contains(BoardingConditions.Service.EXPRESS_BUS, BoardingConditions.Service.INTERCITY_BUS,
                BoardingConditions.Service.DOMESTIC_FLIGHT, BoardingConditions.Service.PASSENGER_BOAT);
    }

    // scripts/routing/jp_direct_sample.py 출력 전용. 원천 파일이 없는 CI에서는 실행하지 않는다.
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "JP_SAMPLE_DIR", matches = ".+")
    void 원천_다섯_판의_일곱_승강장_구간을_대조한다() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var modes = new java.util.HashSet<LegMode>();
        int count = 0;
        try (var files = Files.list(Path.of(System.getenv("JP_SAMPLE_DIR")))) {
            for (var file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                var data = mapper.readTree(file.toFile());
                var settings = mock(RoutingProperties.ProviderSettings.class);
                when(settings.baseUrl()).thenReturn(file.toUri().toString());
                when(settings.commercialUse()).thenReturn(true);
                when(settings.modes()).thenReturn(Set.of(TravelMode.TRANSIT));
                when(settings.cacheTtl()).thenReturn(Duration.ofHours(1));
                var feed = data.get("feed").asText();
                var clock = Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), ZoneOffset.UTC);
                var provider = new DirectTimetableProvider(feed, settings, mapper, clock);
                var pairs = new java.util.HashSet<RouteQuery.StopPair>();
                for (var row : data.get("services")) {
                    var pair = new RouteQuery.StopPair(feed, row.get("origin").asText(),
                            row.get("destination").asText(), LocalDate.of(2026, 12, 9));
                    if (!pairs.add(pair)) continue;
                    var stops = data.get("stops");
                    var q = new RouteQuery(mapper.treeToValue(stops.get(pair.from()), GeoPoint.class),
                            mapper.treeToValue(stops.get(pair.to()), GeoPoint.class),
                            Instant.ofEpochSecond(row.get("start").asLong()).atZone(ZoneId.of("Asia/Tokyo")),
                            TravelMode.TRANSIT, false, query(ZonedDateTime.now(), false).constraints(), pair);
                    var leg = provider.route(q).earliestArrival().orElseThrow().legs().getFirst();
                    assertThat(leg.boarding().serviceDate()).isEqualTo("2026-12-09");
                    assertThat(leg.boarding().tripId()).isEqualTo(feed + ":" + row.get("trip").asText());
                    assertThat(leg.boarding().routeId()).isEqualTo(feed + ":" + row.get("route").asText());
                    assertThat(leg.departure().toEpochSecond()).isEqualTo(row.get("start").asLong());
                    assertThat(leg.arrival().toEpochSecond()).isEqualTo(row.get("end").asLong());
                    assertThat(leg.realtime()).isFalse();
                    assertThat(leg.fare()).isNull();
                    var itineraryQuery = new RouteQuery(q.origin(), q.destination(), q.departAt(), TravelMode.TRANSIT);
                    var unpinned = provider.route(itineraryQuery);
                    if (leg.mode() == LegMode.FERRY) {
                        assertThat(unpinned.status()).isEqualTo(RouteStatus.NOT_COVERED);
                    } else {
                        assertThat(unpinned.earliestArrival().orElseThrow().legs().getFirst().boarding())
                                .isEqualTo(leg.boarding());
                    }
                    modes.add(leg.mode());
                    count++;
                }
            }
        }
        assertThat(count).isEqualTo(7);
        assertThat(modes).containsExactlyInAnyOrder(LegMode.RAIL, LegMode.TRAM, LegMode.SUBWAY, LegMode.BUS, LegMode.FERRY);
    }

    private RouteQuery query(ZonedDateTime at, boolean arriveBy) {
        var direct = new JourneyConstraints(Set.of(), Set.of(), 0, 0, false, false, false, false, false);
        return new RouteQuery(new GeoPoint(35.6, 139.6), new GeoPoint(35.7, 139.7), at, TravelMode.TRANSIT, arriveBy,
                direct, new RouteQuery.StopPair("test", "a", "b", LocalDate.of(2027, 1, 2)));
    }
}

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

    @Test
    void 야간_운행일과_승강장과_초를_맞추고_만료된_판을_거절한다() throws Exception {
        var start = ZonedDateTime.parse("2027-01-03T00:03:12+09:00[Asia/Tokyo]");
        byte[] bytes = """
                {"feed":"test","sha256":"%s","attribution":"fixture","serviceDate":"2027-01-02","zone":"Asia/Tokyo",
                "stops":{"a":{"lat":35.6,"lng":139.6},"b":{"lat":35.7,"lng":139.7}},
                "services":[{"origin":"a","destination":"b","trip":"ride","route":"line","type":109,
                "start":%d,"end":%d,"accessible":null}]}
                """.formatted("b".repeat(64), start.toEpochSecond(), start.toEpochSecond()+61).getBytes();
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

    private RouteQuery query(ZonedDateTime at, boolean arriveBy) {
        var direct = new JourneyConstraints(Set.of(), Set.of(), 0, 0, false, false, false, false, false);
        return new RouteQuery(new GeoPoint(35.6, 139.6), new GeoPoint(35.7, 139.7), at, TravelMode.TRANSIT, arriveBy,
                direct, new RouteQuery.StopPair("test", "a", "b", LocalDate.of(2027, 1, 2)));
    }
}

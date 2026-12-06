package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

class NationalRoadTest {
    @Test void 국내_권역을_연결하되_국경을_넘는_도로와_미승인_수단은_거절한다() throws Exception {
        var s = new RoutingProperties.ProviderSettings("valhalla-cli", true, 1, "file:///road.json", null,
                Set.of(TravelMode.CAR, TravelMode.WALK), List.of(), List.of("KR", "JP"), null, 0, 0,
                null, null, null, false, "OSM", null, null, false, null, null, null, 0, true, false, null, null, null);
        try (var in = getClass().getResourceAsStream("/routing/admin-areas.json")) {
            var areas = AdminAreas.read(in, new ObjectMapper(), 0);
            var busan = new GeoPoint(35.1796,129.0756);
            var fukuoka = new GeoPoint(33.5902,130.4017);
            var now = ZonedDateTime.now();
            assertThat(s.covers(new RouteQuery(busan, new GeoPoint(35.1595,126.8526), now, TravelMode.CAR), areas)).isTrue();
            assertThat(s.covers(new RouteQuery(fukuoka, new GeoPoint(34.6937,135.5023), now, TravelMode.CAR), areas)).isTrue();
            assertThat(s.covers(new RouteQuery(busan, fukuoka, now, TravelMode.CAR), areas)).isFalse();
            assertThat(s.covers(new RouteQuery(fukuoka, busan, now, TravelMode.WALK), areas)).isFalse();
            assertThat(s.covers(new RouteQuery(busan, busan, now, TravelMode.TAXI), areas)).isFalse();
        }
    }
}

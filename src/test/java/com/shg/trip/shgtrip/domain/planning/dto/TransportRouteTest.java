package com.shg.trip.shgtrip.domain.planning.dto;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TransportRouteTest {
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");

    @Test
    void 만료된_시간표는_저장_근거를_남기고_미확인으로_표시한다() {
        var stored = route("GTFS_SCHEDULE", NOW.toString());

        var traveler = stored.forTraveler(NOW);

        assertThat(traveler.confidence()).isEqualTo("ESTIMATED");
        assertThat(traveler.basis()).isEqualTo("UNVERIFIED_SCHEDULE");
        assertThat(traveler.dataVersion()).isEqualTo(stored.dataVersion());
        assertThat(traveler.departAt()).isEqualTo(stored.departAt());
        assertThat(traveler.note()).isNull();
        assertThat(stored.confidence()).isEqualTo("GTFS_SCHEDULE");
    }

    @Test
    void 정상_판과_유효기간이_없는_기존_저장본의_표시를_보존한다() {
        assertThat(route("OFFICIAL_SCHEDULE", NOW.plusSeconds(60).toString()).forTraveler(NOW).confidence())
                .isEqualTo("OFFICIAL_SCHEDULE");
        assertThat(route("GTFS_SCHEDULE", null).forTraveler(NOW).confidence()).isEqualTo("GTFS_SCHEDULE");
        assertThat(route("ROAD_NETWORK", NOW.toString()).forTraveler(NOW).basis()).isEqualTo("ROAD_NETWORK");
    }

    @Test
    void 읽을_수_없는_유효기간은_확인된_시간표로_표시하지_않는다() {
        assertThat(route("OFFICIAL_SCHEDULE", "invalid").forTraveler(NOW).confidence()).isEqualTo("ESTIMATED");
    }

    private static TransportRoute route(String confidence, String expiry) {
        return new TransportRoute(confidence, confidence, "FOUND", "source", "edition",
                1L, 2L, "2026-12-09T10:00:00+09:00", "2026-12-09T10:30:00+09:00",
                0, 0, List.of(), null, NOW.minusSeconds(60).toString(), expiry, "internal");
    }
}

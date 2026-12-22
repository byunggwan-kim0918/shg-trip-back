package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.routing.ProviderAttempt;
import com.shg.trip.shgtrip.domain.routing.ProviderAttempt.Origin;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AttemptStatsTest {
    @Test
    void countsOnlyPhysicalCallsAndCacheHits() {
        var stats = new TripRoutes.Stats();
        for (var origin : Origin.values()) {
            var attempt = new ProviderAttempt("same", RouteStatus.UNAVAILABLE, null,
                    origin == Origin.CACHE, "v1", origin);
            stats.record(RouteResult.of(RouteStatus.UNAVAILABLE, "same", null).withAttempts(List.of(attempt)));
            assertThat(attempt.completedCall()).isEqualTo(origin == Origin.CALLED || origin == Origin.SHARED);
        }
        assertThat(stats.summary().get("providerCalls")).isEqualTo(Map.of("same", 2L));
        assertThat(stats.summary().get("cacheHits")).isEqualTo(Map.of("same", 1L));
        assertThat(stats.summary().get("statuses")).isEqualTo(Map.of("UNAVAILABLE", (long) Origin.values().length));
    }

    @Test
    void oldAttemptsAreNotEvidenceAndJsonDoesNotCarryExecutionState() throws Exception {
        var old = new ProviderAttempt("same", RouteStatus.UNAVAILABLE, null, false, "v1");
        assertThat(old.completedCall()).isFalse();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var called = new ProviderAttempt("same", RouteStatus.UNAVAILABLE, null, false, "v1", Origin.CALLED);
        var json = mapper.writeValueAsString(called);
        assertThat(json).doesNotContain("origin", "CALLED");
        assertThat(mapper.readValue(json, ProviderAttempt.class)).isEqualTo(old);
        assertThat(mapper.writeValueAsString(new TransportLeg("BUS", 1, null, null, null, "v1")))
                .doesNotContain("failedCallVersion", "v1");
    }
}

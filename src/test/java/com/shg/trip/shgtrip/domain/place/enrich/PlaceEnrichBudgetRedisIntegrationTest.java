package com.shg.trip.shgtrip.domain.place.enrich;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
class PlaceEnrichBudgetRedisIntegrationTest {

    @Test
    void sharesDailyAndMonthlyReservationsWithBatchLedger() {
        int port = Integer.parseInt(System.getenv("PLACE_TEST_VALKEY_PORT"));
        var factory = new LettuceConnectionFactory("127.0.0.1", port);
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var clock = Clock.fixed(Instant.parse("2001-03-09T16:00:00Z"), ZoneOffset.UTC);
            var budget = new PlaceEnrichBudget(redis, clock, 60, 300);
            ReflectionTestUtils.setField(budget, "sharedLedger", true);
            ReflectionTestUtils.setField(budget, "enrichReservation", 750L);
            ReflectionTestUtils.setField(budget, "embedReservation", 8L);
            String enrich = "route:budget:{llm-enrich}:usd:";
            String embed = "route:budget:{llm-embedding}:usd:";
            var keys = List.of(enrich + "d:2001-03-10", enrich + "mo:2001-03",
                    embed + "d:2001-03-10", embed + "mo:2001-03");
            redis.opsForValue().set(keys.getFirst(), "499251");
            assertThat(budget.tryAcquire()).isFalse();
            assertThat(redis.opsForValue().multiGet(keys)).containsExactly("499251", null, null, null);

            redis.opsForValue().set(keys.getFirst(), "499250");
            assertThat(budget.tryAcquire()).isTrue();
            assertThat(redis.opsForValue().multiGet(keys)).containsExactly("500000", "750", "8", "8");
            assertThat(budget.tryAcquire()).isFalse();
        } finally {
            factory.destroy();
        }
    }
}

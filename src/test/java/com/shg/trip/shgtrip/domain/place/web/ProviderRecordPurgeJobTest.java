package com.shg.trip.shgtrip.domain.place.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ProviderRecordPurgeJobTest {

    @Test
    @DisplayName("Hot Pepper 원문은 매시 정리에서도 24시간을 넘기지 않게 23시간이 지나면 지운다")
    void purgesHotPepperRecordsBefore24Hours() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

        new ProviderRecordPurgeJob(jdbc, clock).purge();

        verify(jdbc).update(eq("DELETE FROM provider_records WHERE provider = ? AND fetched_at < ?"), eq("hotpepper"),
                eq(Timestamp.from(Instant.parse("2026-11-30T13:00:00Z"))));
    }
}

package com.shg.trip.shgtrip.domain.place.web;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Hot Pepper 원문(provider_records)을 받은 지 MAX_AGE가 지나면 지운다. 이용 규약은 받은 정보를 24시간 안에 갱신하거나 지우게 해,
 * 수집 배치가 멈춘 날에도 웹 서버가 지운다. 매시 돌아 행이 남는 시간은 MAX_AGE + 1시간 이하다. 읽는 쪽은 provider_records_fresh 뷰만 쓴다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProviderRecordPurgeJob {

    static final String PROVIDER = "hotpepper";
    /** 매시 실행이라 24시간 안에 지우려면 한 시간 앞당긴다. */
    static final Duration MAX_AGE = Duration.ofHours(23);

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    @Scheduled(cron = "0 15 * * * *", zone = "UTC")
    public void purge() {
        Instant cutoff = Instant.now(clock).minus(MAX_AGE);
        int deleted = jdbcTemplate.update("DELETE FROM provider_records WHERE provider = ? AND fetched_at < ?", PROVIDER,
                Timestamp.from(cutoff));
        if (deleted > 0) log.info("공급자 원문 기한 지난 행 정리 {}건", deleted);
    }
}

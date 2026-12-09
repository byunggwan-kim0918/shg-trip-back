package com.shg.trip.shgtrip.domain.planning.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Component
@Profile("!batch & !eval")
@RequiredArgsConstructor
public class CandidateUsageJob {

    private static final int BATCH_SIZE = 32;
    private static final int BACKLOG_SAMPLE_LIMIT = 4097;
    private static final int BACKLOG_WARN_SECONDS = 300;

    private static final String PENDING = """
            NOT candidate_usage_processed
              AND pipeline IN ('trip', 'trip-candidates') AND search_pool_size > 0
            """;

    private static final String APPLY_TRACES = """
            WITH pending AS MATERIALIZED (
                SELECT id, candidates, created_at FROM generation_traces
                WHERE %s
                ORDER BY created_at, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            ), observations AS (
                SELECT CASE WHEN candidate.value::text ~ '^[0-9]+$'
                            THEN candidate.value::text::bigint END AS place_id, pending.created_at
                FROM pending
                CROSS JOIN LATERAL jsonb_path_query(
                    CASE WHEN jsonb_typeof(pending.candidates) = 'array' THEN pending.candidates ELSE '[]'::jsonb END,
                    '$[*].placeId ? (@.type() == "number" && @ >= 1 && @ <= 9223372036854775807)'
                ) AS candidate(value)
            ), latest AS (
                SELECT place_id, max(created_at) AS seen_at
                FROM observations WHERE place_id IS NOT NULL GROUP BY place_id
            ), updated AS (
                UPDATE places p SET last_candidate_at = latest.seen_at
                FROM latest
                WHERE p.id = latest.place_id
                  AND (p.last_candidate_at IS NULL OR p.last_candidate_at < latest.seen_at)
                RETURNING p.id
            ), completed AS (
                UPDATE generation_traces t SET candidate_usage_processed = true
                FROM pending WHERE t.id = pending.id
                RETURNING t.id
            )
            SELECT (SELECT count(*) FROM completed) AS traces, (SELECT count(*) FROM updated) AS places
            """.formatted(PENDING);

    private static final String BACKLOG = """
            SELECT count(*) AS pending, COALESCE(extract(epoch FROM now() - min(created_at)), 0)::bigint AS oldest_seconds
            FROM (
                SELECT created_at FROM generation_traces
                WHERE %s
                ORDER BY created_at, id
                LIMIT ?
            ) sample
            """.formatted(PENDING);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    @Async("candidateUsageExecutor")
    @Scheduled(fixedDelayString = "${place.candidate-usage.interval:PT1M}",
               initialDelayString = "${place.candidate-usage.interval:PT1M}")
    public void refresh() {
        try {
            Refresh result = transactions.execute(status -> applyBatch());
            if (result == null || result.counts().traces() == 0 && result.backlog().pending() == 0) return;
            Backlog backlog = result.backlog();
            String pending = backlog.pending() == BACKLOG_SAMPLE_LIMIT ? ">4096" : Integer.toString(backlog.pending());
            log.info("장소 후보 추적 반영 traces={} places={} pending={} oldestSeconds={}",
                    result.counts().traces(), result.counts().places(), pending, backlog.oldestSeconds());
            if (backlog.oldestSeconds() >= BACKLOG_WARN_SECONDS) {
                log.warn("장소 후보 추적 반영 지연 pending={} oldestSeconds={}", pending, backlog.oldestSeconds());
            }
        } catch (DataAccessException | TransactionException e) {
            log.warn("장소 후보 추적 반영 실패. 다음 실행에서 재시도: {}", e.getMostSpecificCause().getMessage());
        }
    }

    private Refresh applyBatch() {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(21350, 1)", Boolean.class))) {
            return null;
        }
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        jdbc.execute("SET LOCAL statement_timeout = '45s'");
        var counts = jdbc.queryForObject(APPLY_TRACES,
                (rs, row) -> new Counts(rs.getInt("traces"), rs.getInt("places")), BATCH_SIZE);
        var backlog = jdbc.queryForObject(BACKLOG,
                (rs, row) -> new Backlog(rs.getInt("pending"), rs.getLong("oldest_seconds")), BACKLOG_SAMPLE_LIMIT);
        return new Refresh(counts, backlog);
    }

    private record Refresh(Counts counts, Backlog backlog) {}
    private record Counts(int traces, int places) {}
    private record Backlog(int pending, long oldestSeconds) {}
}

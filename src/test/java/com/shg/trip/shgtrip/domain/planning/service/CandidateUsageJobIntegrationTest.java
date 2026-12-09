package com.shg.trip.shgtrip.domain.planning.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
class CandidateUsageJobIntegrationTest {

    private static final OffsetDateTime OLD = OffsetDateTime.parse("2026-12-01T10:00:00Z");
    private static final OffsetDateTime RECENT = OLD.plusHours(1);

    private final String schema = "candidate_usage_test_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DriverManagerDataSource dataSource;
    private CandidateUsageJob job;

    @BeforeEach
    void start() {
        var env = System.getenv();
        String url = "jdbc:postgresql://" + env.getOrDefault("DB_HOST", "localhost")
                + ":" + env.getOrDefault("DB_PORT", "5432") + "/" + env.getOrDefault("DB_NAME", "trip");
        var source = new DriverManagerDataSource(url, env.getOrDefault("DB_USERNAME", "postgres"),
                env.getOrDefault("DB_PASSWORD", "testpassword123"));
        admin = new JdbcTemplate(source);
        admin.execute("CREATE SCHEMA " + schema);
        source.setSchema(schema);
        dataSource = source;
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE generation_traces (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    candidates jsonb, created_at timestamptz, pipeline text, search_pool_size integer);
                CREATE TABLE places (id bigint PRIMARY KEY, last_candidate_at timestamptz);
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V99__batch_candidate_usage_from_traces.sql"))
                .execute(source);
        job = new CandidateUsageJob(jdbc, new TransactionTemplate(new JdbcTransactionManager(source)));
    }

    @AfterEach
    void clean() {
        if (admin == null) return;
        if (dataSource != null) dataSource.setSchema(null);
        admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void drainsBoundedBatchesAndKeepsNewestCandidateTime() {
        jdbc.update("INSERT INTO places VALUES (1, NULL), (2, ?), (3, NULL)", RECENT.plusHours(1));
        trace("trip", OLD, """
                [{"placeId":1},{"placeId":2},{"placeId":3.5},{"placeId":9223372036854775808},
                 {"placeId":null},{"placeId":"3"},{}]
                """);
        trace("trip-candidates", RECENT, "[{\"placeId\":1},{\"placeId\":1},{\"placeId\":999}]");
        trace("v2", RECENT, "[{\"placeId\":3}]");
        for (int i = 0; i < 31; i++) trace("trip", RECENT.plusMinutes(i + 1L), "{}");

        job.refresh();

        assertThat(processed()).isEqualTo(32);
        assertThat(candidateTime(1)).isEqualTo(RECENT);
        assertThat(candidateTime(2)).isEqualTo(RECENT.plusHours(1));
        assertThat(candidateTime(3)).isNull();

        job.refresh();
        assertThat(processed()).isEqualTo(33);
        job.refresh();
        assertThat(processed()).isEqualTo(33);
    }

    @Test
    void lockedPlaceRollsBackBatchAndReadsContinueUntilRetry() throws Exception {
        jdbc.update("INSERT INTO places VALUES (1, NULL)");
        trace("trip-candidates", RECENT, "[{\"placeId\":1}]");

        try (var blocker = dataSource.getConnection(); var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT id FROM places WHERE id = 1 FOR UPDATE").close();
            var refresh = CompletableFuture.runAsync(job::refresh);
            assertThat(candidateTime(1)).isNull();
            refresh.get(8, TimeUnit.SECONDS);
            assertThat(processed()).isZero();
            blocker.commit();
        }

        job.refresh();
        assertThat(processed()).isEqualTo(1);
        assertThat(candidateTime(1)).isEqualTo(RECENT);
    }

    private void trace(String pipeline, OffsetDateTime created, String candidates) {
        jdbc.update("""
                INSERT INTO generation_traces (candidates, created_at, pipeline, search_pool_size)
                VALUES (CAST(? AS jsonb), ?, ?, 1)
                """, candidates, created, pipeline);
    }

    private int processed() {
        return jdbc.queryForObject("SELECT count(*) FROM generation_traces WHERE candidate_usage_processed", Integer.class);
    }

    private OffsetDateTime candidateTime(long id) {
        return jdbc.queryForObject("SELECT last_candidate_at FROM places WHERE id = ?", OffsetDateTime.class, id);
    }
}

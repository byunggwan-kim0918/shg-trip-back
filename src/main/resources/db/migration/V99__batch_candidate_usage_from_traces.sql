ALTER TABLE generation_traces
    ADD COLUMN candidate_usage_processed boolean NOT NULL DEFAULT false;

CREATE INDEX idx_generation_traces_candidate_usage_pending
    ON generation_traces (created_at, id)
    WHERE NOT candidate_usage_processed
      AND pipeline IN ('trip', 'trip-candidates') AND search_pool_size > 0;

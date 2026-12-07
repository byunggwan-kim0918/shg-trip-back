SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';

ALTER TABLE itineraries ADD COLUMN resumed_generation_job_id UUID;

CREATE UNIQUE INDEX uq_itineraries_resumed_generation_job
    ON itineraries (resumed_generation_job_id)
    WHERE resumed_generation_job_id IS NOT NULL;

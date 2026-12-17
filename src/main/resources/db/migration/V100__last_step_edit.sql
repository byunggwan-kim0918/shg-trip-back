-- Only the last successful versioned step edit is undoable. Never put private notes in analytics.
ALTER TABLE itineraries ADD COLUMN last_step_edit JSONB;

ALTER TABLE places DROP CONSTRAINT chk_places_deactivated_reason;
ALTER TABLE places ADD CONSTRAINT chk_places_deactivated_reason
    CHECK (deactivated_reason IN ('stale', 'policy', 'catalog')) NOT VALID;

ALTER TABLE place_quality_holds
    ADD COLUMN scope text NOT NULL DEFAULT 'place'
        CHECK (scope IN ('place', 'name_only', 'vector', 'fields')),
    ADD COLUMN listing_category text,
    ADD COLUMN listing_notice text,
    ADD CONSTRAINT chk_place_hold_listing CHECK (
        (scope = 'name_only' AND listing_category IS NOT NULL AND listing_notice IS NOT NULL)
        OR (scope <> 'name_only' AND listing_category IS NULL AND listing_notice IS NULL)
    );

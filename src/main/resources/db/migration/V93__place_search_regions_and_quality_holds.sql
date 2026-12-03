-- Verified additional geographic membership. A province code never implies city membership.
CREATE TABLE IF NOT EXISTS place_search_regions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    place_id bigint NOT NULL REFERENCES places(id),
    region varchar(100) NOT NULL,
    UNIQUE (region, place_id)
);

-- The original row and its enrichment remain available to historical references and auditors.
CREATE TABLE IF NOT EXISTS place_quality_holds (
    place_id bigint PRIMARY KEY REFERENCES places(id),
    evidence_ref text NOT NULL
);

CREATE TABLE IF NOT EXISTS place_search_aliases (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    place_id bigint NOT NULL REFERENCES places(id),
    name_key text NOT NULL,
    UNIQUE (name_key, place_id)
);

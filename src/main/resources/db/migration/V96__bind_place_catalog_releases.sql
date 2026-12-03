CREATE TABLE place_catalog_releases (
    country varchar(2) PRIMARY KEY CHECK (country ~ '^[A-Z]{2}$'),
    generation bigint NOT NULL CHECK (generation > 0),
    sha256 varchar(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    object_version text NOT NULL CHECK (length(object_version) > 0 AND object_version <> 'null'),
    changed_at timestamptz NOT NULL DEFAULT now()
);

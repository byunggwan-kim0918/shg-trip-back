"""Restore observed claims carried by an identity-checked catalog row."""
ARCHIVE_FIELDS = ("opening_hours", "opening_hours_source", "recognized_evidence_json")
HOURS_SOURCE = ("official", "site", "tourism", "listing", "reference")


def archive_projection(columns):
    return ", ".join(field if field in columns else f"NULL::VARCHAR AS {field}" for field in ARCHIVE_FIELDS)


def hours_source(hours, source):
    return source if hours and hours.strip() and source in HOURS_SOURCE else None


def restore_claims(conn, places, params=(), *, newer_reviewed=False):
    """Keep the original observation; an existing or withdrawn claim takes precedence."""
    from psycopg import sql

    on_conflict = sql.SQL("DO NOTHING")
    if newer_reviewed:
        on_conflict = sql.SQL("""
            DO UPDATE SET value=excluded.value, evidence=excluded.evidence,
                observed_at=excluded.observed_at, superseded_at=NULL
            WHERE excluded.method='reviewed' AND excluded.observed_at > place_fact_claims.observed_at
        """)
    return conn.execute(sql.SQL("""
        INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence, observed_at)
        SELECT p.place_id,c.field,c.value,c.source_kind,c.source_ref,c.method,c.evidence,c.observed_at
        FROM ({}) p
        CROSS JOIN LATERAL jsonb_to_recordset(p.claims) AS c(
            field varchar(32),value jsonb,source_kind varchar(16),source_ref text,
            method varchar(16),evidence text,observed_at timestamptz)
        WHERE c.source_kind IN ('OFFICIAL','TOURISM','OPEN_DATA','REFERENCE','LISTING')
          AND c.field <> '' AND jsonb_typeof(c.value)='object' AND c.source_ref <> ''
          AND c.method <> '' AND c.observed_at IS NOT NULL
        ORDER BY c.observed_at DESC
        ON CONFLICT (place_id,field,source_ref,method) {}
    """).format(places, on_conflict), params).rowcount

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- One row per distinct uploaded file. raw_text is the normalised extracted text that source
-- offsets point into. Identical files, or re-saves with identical text, are rejected by these keys.
CREATE TABLE source_document (
    id           BIGSERIAL PRIMARY KEY,
    filename     TEXT        NOT NULL,
    file_format  TEXT        NOT NULL,
    file_size    BIGINT      NOT NULL,
    file_sha256  CHAR(64)    NOT NULL UNIQUE,
    text_sha256  CHAR(64)    NOT NULL UNIQUE,
    document_date TIMESTAMPTZ,
    raw_text     TEXT        NOT NULL,
    found_count  INTEGER     NOT NULL,
    new_count    INTEGER     NOT NULL,
    updated_count INTEGER    NOT NULL,
    duplicate_count INTEGER  NOT NULL,
    ingested_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One row per distinct warning. natural_key is what makes monthly summaries that repeat the
-- same NOTAM collapse into a single row: repeats only add a warning_source link.
CREATE TABLE warning (
    id             BIGSERIAL PRIMARY KEY,
    natural_key    TEXT        NOT NULL UNIQUE,
    warning_type   TEXT        NOT NULL CHECK (warning_type IN ('NAVAREA', 'NOTAM')),
    identifier     TEXT        NOT NULL,
    series         TEXT,
    navarea        TEXT,
    fir            TEXT,
    location_icao  TEXT,
    location_name  TEXT,
    issuing_country CHAR(2),
    countries      TEXT[]      NOT NULL DEFAULT '{}',
    severity       TEXT        NOT NULL CHECK (severity IN ('CRITICAL', 'HIGH', 'MEDIUM', 'LOW', 'INFO')),
    severity_rank  SMALLINT    NOT NULL,
    category       TEXT        NOT NULL,
    subject        TEXT,
    q_code         TEXT,
    place          TEXT,
    general_area   TEXT,
    issued_at      TIMESTAMPTZ,
    valid_from     TIMESTAMPTZ,
    valid_to       TIMESTAMPTZ,
    valid_to_estimated BOOLEAN NOT NULL DEFAULT FALSE,
    permanent      BOOLEAN     NOT NULL DEFAULT FALSE,
    schedule       TEXT,
    lower_limit    TEXT,
    upper_limit    TEXT,
    body           TEXT        NOT NULL,
    content_hash   CHAR(64)    NOT NULL,
    cancel_keys    TEXT[]      NOT NULL DEFAULT '{}',
    cancelled_by   TEXT,
    cancelled_at   TIMESTAMPTZ,
    area_count     INTEGER     NOT NULL DEFAULT 0,
    source_date    TIMESTAMPTZ,
    revision       INTEGER     NOT NULL DEFAULT 1,
    first_seen     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen      TIMESTAMPTZ NOT NULL DEFAULT now(),
    sort_time      TIMESTAMPTZ GENERATED ALWAYS AS (COALESCE(valid_from, issued_at, valid_to)) STORED,
    validity       TSTZRANGE   GENERATED ALWAYS AS (tstzrange(valid_from, valid_to, '[]')) STORED,
    search_text    TEXT        GENERATED ALWAYS AS (
        identifier || ' ' || COALESCE(location_icao, '') || ' ' || COALESCE(location_name, '') || ' ' ||
        COALESCE(place, '') || ' ' || COALESCE(general_area, '') || ' ' || COALESCE(subject, '') || ' ' || body
    ) STORED,
    CONSTRAINT valid_range CHECK (valid_from IS NULL OR valid_to IS NULL OR valid_from <= valid_to)
);

CREATE INDEX warning_recent_idx     ON warning (sort_time DESC NULLS LAST, id DESC);
CREATE INDEX warning_severity_idx   ON warning (severity_rank DESC, sort_time DESC NULLS LAST, id DESC);
CREATE INDEX warning_type_idx       ON warning (warning_type, sort_time DESC NULLS LAST);
CREATE INDEX warning_category_idx   ON warning (category);
CREATE INDEX warning_validity_idx   ON warning USING GIST (validity);
CREATE INDEX warning_countries_idx  ON warning USING GIN (countries);
CREATE INDEX warning_cancel_idx     ON warning USING GIN (cancel_keys);
CREATE INDEX warning_search_idx     ON warning USING GIN (search_text gin_trgm_ops);

-- Each warning may hold several shapes, such as the (A), (B), (C) danger areas of one NAVAREA.
-- geom is repaired for spatial queries; vertices keep the published order for display.
CREATE TABLE warning_area (
    id           BIGSERIAL PRIMARY KEY,
    warning_id   BIGINT   NOT NULL REFERENCES warning (id) ON DELETE CASCADE,
    seq          INTEGER  NOT NULL,
    label        TEXT,
    shape        TEXT     NOT NULL CHECK (shape IN ('POLYGON', 'LINE', 'POINT', 'CIRCLE')),
    radius_nm    DOUBLE PRECISION,
    location_source TEXT  NOT NULL CHECK (location_source IN ('COORDINATES', 'Q_LINE', 'AERODROME')),
    vertices     JSONB    NOT NULL,
    geom         geometry(Geometry, 4326) NOT NULL
);

CREATE INDEX warning_area_warning_idx ON warning_area (warning_id);
CREATE INDEX warning_area_geom_idx    ON warning_area USING GIST (geom);

-- Provenance: which documents mentioned a warning, and where in their text.
CREATE TABLE warning_source (
    warning_id   BIGINT  NOT NULL REFERENCES warning (id) ON DELETE CASCADE,
    document_id  BIGINT  NOT NULL REFERENCES source_document (id) ON DELETE CASCADE,
    start_offset INTEGER NOT NULL,
    end_offset   INTEGER NOT NULL,
    PRIMARY KEY (warning_id, document_id)
);

CREATE INDEX warning_source_document_idx ON warning_source (document_id);

-- A later document changed the content of a known warning. The superseded version is kept here.
CREATE TABLE warning_revision (
    id          BIGSERIAL PRIMARY KEY,
    warning_id  BIGINT      NOT NULL REFERENCES warning (id) ON DELETE CASCADE,
    revision    INTEGER     NOT NULL,
    body        TEXT        NOT NULL,
    valid_from  TIMESTAMPTZ,
    valid_to    TIMESTAMPTZ,
    replaced_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX warning_revision_warning_idx ON warning_revision (warning_id, revision DESC);

-- The layer GeoServer publishes. Arrays and ranges are flattened because WMS CQL filters cannot
-- use them; countries_text is delimited as |IN|BD| so a LIKE can match one whole code.
CREATE VIEW v_warning_area AS
SELECT a.id AS area_id,
       a.warning_id,
       a.label,
       a.shape,
       a.radius_nm,
       a.location_source,
       a.geom,
       w.warning_type,
       w.identifier,
       w.severity,
       w.severity_rank,
       w.category,
       w.valid_from,
       w.valid_to,
       w.permanent,
       w.cancelled_at,
       w.place,
       w.location_icao,
       w.search_text,
       '|' || array_to_string(w.countries, '|') || '|' AS countries_text
FROM warning_area a
JOIN warning w ON w.id = a.warning_id;

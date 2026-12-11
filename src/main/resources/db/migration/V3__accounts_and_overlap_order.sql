-- Accounts and the security log live in their own schema. The database view and GeoServer only see the
-- application schema, so password hashes are never shown or served, even to an administrator.
CREATE SCHEMA IF NOT EXISTS auth;

CREATE TABLE auth.app_user (
    id                   BIGSERIAL   PRIMARY KEY,
    username             TEXT        NOT NULL,
    password_hash        TEXT        NOT NULL,
    role                 TEXT        NOT NULL,
    enabled              BOOLEAN     NOT NULL DEFAULT TRUE,
    must_change_password BOOLEAN     NOT NULL DEFAULT TRUE,
    failed_attempts      INTEGER     NOT NULL DEFAULT 0,
    locked_until         TIMESTAMPTZ,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by           TEXT,
    password_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_login_at        TIMESTAMPTZ,
    CONSTRAINT app_user_role CHECK (role IN ('ADMIN', 'USER')),
    CONSTRAINT app_user_name CHECK (username ~ '^[a-z0-9][a-z0-9._-]{2,31}$')
);
CREATE UNIQUE INDEX app_user_username ON auth.app_user (username);

CREATE TABLE auth.audit_event (
    id       BIGSERIAL   PRIMARY KEY,
    at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    actor    TEXT,
    address  TEXT,
    event    TEXT        NOT NULL,
    target   TEXT,
    detail   TEXT
);
CREATE INDEX audit_event_at ON auth.audit_event (at DESC);

-- Who stored each document.
ALTER TABLE source_document ADD COLUMN uploaded_by TEXT;

-- The map draws large areas first, so smaller areas inside or across them stay visible and clickable.
-- Planar area is enough for ordering and costs far less than a geodesic one.
CREATE OR REPLACE VIEW v_warning_area AS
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
       '|' || array_to_string(w.countries, '|') || '|' AS countries_text,
       ST_Area(a.geom) AS draw_size
FROM warning_area a
JOIN warning w ON w.id = a.warning_id;

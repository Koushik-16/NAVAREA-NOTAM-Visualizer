-- NAVTEX messages are a service of their own, beside NAVAREA, NOTAM and coastal warnings.
ALTER TABLE warning DROP CONSTRAINT warning_warning_type_check;
ALTER TABLE warning ADD CONSTRAINT warning_warning_type_check
    CHECK (warning_type IN ('NAVAREA', 'NOTAM', 'COASTAL', 'NAVTEX'));

-- The NAVTEX message identifiers (B1B2B3B4, such as "HA16 JA57": station, subject and serial number) that
-- broadcast a warning, and the charts it affects. Space separated, so the search column below can hold them.
ALTER TABLE warning
    ADD COLUMN navtex_ids TEXT,
    ADD COLUMN charts     TEXT;

-- The search column gains both, so a search for "HA16" or a chart number finds the warning.
-- The GeoServer view reads it, so the view is rebuilt with it, unchanged otherwise.
DROP VIEW v_warning_area;
DROP INDEX warning_search_idx;
ALTER TABLE warning DROP COLUMN search_text;
ALTER TABLE warning ADD COLUMN search_text TEXT GENERATED ALWAYS AS (
    identifier || ' ' || COALESCE(navtex_ids, '') || ' ' || COALESCE(location_icao, '') || ' ' || COALESCE(location_name, '') || ' ' ||
    COALESCE(place, '') || ' ' || COALESCE(general_area, '') || ' ' || COALESCE(subject, '') || ' ' || COALESCE(charts, '') || ' ' || body
) STORED;
CREATE INDEX warning_search_idx ON warning USING GIN (search_text gin_trgm_ops);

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
       '|' || array_to_string(w.countries, '|') || '|' AS countries_text,
       ST_Area(a.geom) AS draw_size
FROM warning_area a
JOIN warning w ON w.id = a.warning_id;

-- Where a file sat inside a folder an administrator uploaded whole, such as "2026/July/HA16.txt".
ALTER TABLE source_document ADD COLUMN folder_path TEXT;

-- Planned voyages. A route belongs to the account that made it; shared routes can be opened, not changed, by everyone.
CREATE TABLE route (
    id            BIGSERIAL        PRIMARY KEY,
    name          TEXT             NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    owner         TEXT             NOT NULL,
    shared        BOOLEAN          NOT NULL DEFAULT FALSE,
    notes         TEXT             CHECK (length(notes) <= 4000),
    departure     TIMESTAMPTZ,
    speed_kn      DOUBLE PRECISION NOT NULL CHECK (speed_kn > 0 AND speed_kn <= 60),
    corridor_nm   DOUBLE PRECISION NOT NULL CHECK (corridor_nm >= 0 AND corridor_nm <= 200),
    length_nm     DOUBLE PRECISION NOT NULL,
    duration_h    DOUBLE PRECISION NOT NULL,
    -- The path as sailed: every leg along its great circle or rhumb line, and the turns at the waypoints.
    geom          geometry(LineString, 4326) NOT NULL,
    version       INTEGER          NOT NULL DEFAULT 1,
    created_at    TIMESTAMPTZ      NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ      NOT NULL DEFAULT now()
);
CREATE INDEX route_owner_idx ON route (owner, updated_at DESC);
CREATE INDEX route_shared_idx ON route (updated_at DESC) WHERE shared;
CREATE INDEX route_geom_idx ON route USING GIST (geom);

-- The waypoints of a route, in order. The leg from a waypoint to the next follows leg_type at speed_kn;
-- turn_radius_nm rounds the turn at the waypoint into an arc, as a ship turns.
CREATE TABLE route_waypoint (
    route_id       BIGINT           NOT NULL REFERENCES route (id) ON DELETE CASCADE,
    seq            INTEGER          NOT NULL,
    name           TEXT             CHECK (length(name) <= 60),
    lat            DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon            DOUBLE PRECISION NOT NULL CHECK (lon BETWEEN -180 AND 180),
    leg_type       TEXT             NOT NULL DEFAULT 'GC' CHECK (leg_type IN ('GC', 'RL')),
    speed_kn       DOUBLE PRECISION CHECK (speed_kn > 0 AND speed_kn <= 60),
    turn_radius_nm DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (turn_radius_nm >= 0 AND turn_radius_nm <= 50),
    geom           geometry(Point, 4326) GENERATED ALWAYS AS (ST_SetSRID(ST_MakePoint(lon, lat), 4326)) STORED,
    PRIMARY KEY (route_id, seq)
);

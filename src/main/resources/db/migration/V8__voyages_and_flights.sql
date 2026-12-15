-- Voyage fuel: the ship's consumption at its design speed. Fuel at another speed goes with the cube of the speed.
ALTER TABLE route
    ADD COLUMN fuel_t_per_day  DOUBLE PRECISION CHECK (fuel_t_per_day IS NULL OR (fuel_t_per_day > 0 AND fuel_t_per_day <= 1000)),
    ADD COLUMN design_speed_kn DOUBLE PRECISION CHECK (design_speed_kn IS NULL OR (design_speed_kn > 0 AND design_speed_kn <= 60));

-- AIS: the ships heard and their positions, kept for a set number of days, so past voyages can be drawn.
CREATE TABLE ais_ship (
    mmsi        BIGINT      PRIMARY KEY CHECK (mmsi BETWEEN 0 AND 999999999),
    name        TEXT        CHECK (length(name) <= 40),
    callsign    TEXT        CHECK (length(callsign) <= 10),
    ship_type   SMALLINT,
    destination TEXT        CHECK (length(destination) <= 40),
    first_seen  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ais_ship_last_seen_idx ON ais_ship (last_seen DESC);

CREATE TABLE ais_position (
    mmsi       BIGINT           NOT NULL,
    at         TIMESTAMPTZ      NOT NULL,
    lat        DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon        DOUBLE PRECISION NOT NULL CHECK (lon BETWEEN -180 AND 180),
    sog        REAL,
    cog        REAL,
    nav_status SMALLINT,
    PRIMARY KEY (mmsi, at)
);
CREATE INDEX ais_position_at_idx ON ais_position (at);

-- Navigation data imported by an administrator: waypoints (fixes) and airway segments, from X-Plane
-- earth_fix.dat / earth_awy.dat or ARINC 424 files. Each import replaces the rows from the same kind of source.
CREATE TABLE nav_fix (
    id     BIGSERIAL        PRIMARY KEY,
    ident  TEXT             NOT NULL CHECK (length(ident) BETWEEN 1 AND 8),
    region TEXT             CHECK (length(region) <= 4),
    lat    DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon    DOUBLE PRECISION NOT NULL CHECK (lon BETWEEN -180 AND 180),
    source TEXT             NOT NULL CHECK (source IN ('XPLANE', 'ARINC424'))
);
CREATE INDEX nav_fix_ident_idx ON nav_fix (ident);

CREATE TABLE airway_segment (
    id          BIGSERIAL        PRIMARY KEY,
    airway      TEXT             NOT NULL CHECK (length(airway) BETWEEN 1 AND 8),
    from_ident  TEXT             NOT NULL CHECK (length(from_ident) <= 8),
    from_lat    DOUBLE PRECISION NOT NULL,
    from_lon    DOUBLE PRECISION NOT NULL,
    to_ident    TEXT             NOT NULL CHECK (length(to_ident) <= 8),
    to_lat      DOUBLE PRECISION NOT NULL,
    to_lon      DOUBLE PRECISION NOT NULL,
    -- B: both ways; F: only from -> to.
    direction   CHAR(1)          NOT NULL DEFAULT 'B' CHECK (direction IN ('B', 'F')),
    -- L: lower airspace, H: upper, B: both.
    level       CHAR(1)          NOT NULL DEFAULT 'B' CHECK (level IN ('L', 'H', 'B')),
    lower_fl    INTEGER          CHECK (lower_fl BETWEEN 0 AND 999),
    upper_fl    INTEGER          CHECK (upper_fl BETWEEN 0 AND 999),
    source      TEXT             NOT NULL CHECK (source IN ('XPLANE', 'ARINC424'))
);
CREATE INDEX airway_segment_airway_idx ON airway_segment (airway);

-- Aircraft performance profiles an account made for its own flight plans (built-in types live in the code).
CREATE TABLE aircraft_profile (
    id                BIGSERIAL        PRIMARY KEY,
    owner             TEXT             NOT NULL,
    name              TEXT             NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    type_designator   TEXT             NOT NULL CHECK (type_designator ~ '^[A-Z0-9]{2,4}$'),
    wake              CHAR(1)          NOT NULL CHECK (wake IN ('L', 'M', 'H', 'J')),
    equipment         TEXT             NOT NULL CHECK (equipment ~ '^[A-Z0-9]{1,40}$'),
    surveillance      TEXT             NOT NULL CHECK (surveillance ~ '^[A-Z0-9]{0,20}$'),
    fuel_unit         TEXT             NOT NULL CHECK (fuel_unit IN ('KG', 'LB', 'L', 'USG')),
    cruise_tas_kn     DOUBLE PRECISION NOT NULL CHECK (cruise_tas_kn BETWEEN 40 AND 700),
    cruise_fuel_h     DOUBLE PRECISION NOT NULL CHECK (cruise_fuel_h > 0 AND cruise_fuel_h <= 20000),
    climb_tas_kn      DOUBLE PRECISION NOT NULL CHECK (climb_tas_kn BETWEEN 40 AND 600),
    climb_fpm         DOUBLE PRECISION NOT NULL CHECK (climb_fpm BETWEEN 100 AND 8000),
    climb_fuel_h      DOUBLE PRECISION NOT NULL CHECK (climb_fuel_h > 0 AND climb_fuel_h <= 30000),
    descent_tas_kn    DOUBLE PRECISION NOT NULL CHECK (descent_tas_kn BETWEEN 40 AND 600),
    descent_fpm       DOUBLE PRECISION NOT NULL CHECK (descent_fpm BETWEEN 100 AND 8000),
    descent_fuel_h    DOUBLE PRECISION NOT NULL CHECK (descent_fuel_h > 0 AND descent_fuel_h <= 20000),
    taxi_fuel         DOUBLE PRECISION NOT NULL CHECK (taxi_fuel >= 0 AND taxi_fuel <= 5000),
    max_fuel          DOUBLE PRECISION NOT NULL CHECK (max_fuel > 0 AND max_fuel <= 400000),
    ceiling_fl        INTEGER          NOT NULL CHECK (ceiling_fl BETWEEN 10 AND 600),
    -- Final reserve: 30 minutes holding for turbine aircraft, 45 for piston engines (ICAO Annex 6).
    reserve_min       INTEGER          NOT NULL DEFAULT 30 CHECK (reserve_min BETWEEN 10 AND 120),
    created_at        TIMESTAMPTZ      NOT NULL DEFAULT now(),
    CONSTRAINT aircraft_profile_name UNIQUE (owner, name)
);

-- Flights: planned ones (the plan's inputs, re-read and re-planned on opening) and flown ones (an imported track).
CREATE TABLE flight (
    id           BIGSERIAL        PRIMARY KEY,
    owner        TEXT             NOT NULL,
    shared       BOOLEAN          NOT NULL DEFAULT FALSE,
    kind         TEXT             NOT NULL CHECK (kind IN ('PLANNED', 'FLOWN')),
    name         TEXT             NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    origin       TEXT             CHECK (length(origin) <= 40),
    destination  TEXT             CHECK (length(destination) <= 40),
    departure    TIMESTAMPTZ,
    distance_nm  DOUBLE PRECISION NOT NULL,
    duration_h   DOUBLE PRECISION,
    fuel         DOUBLE PRECISION,
    fuel_unit    TEXT,
    -- PLANNED: the checked plan request. FLOWN: the track points [lat, lon, altitude ft or null, epoch seconds or null].
    detail       JSONB            NOT NULL,
    geom         geometry(LineString, 4326) NOT NULL,
    version      INTEGER          NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ      NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ      NOT NULL DEFAULT now()
);
CREATE INDEX flight_owner_idx ON flight (owner, updated_at DESC);
CREATE INDEX flight_shared_idx ON flight (updated_at DESC) WHERE shared;

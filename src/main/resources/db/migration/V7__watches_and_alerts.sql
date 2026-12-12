-- Watches: an area drawn on the chart, or a saved route, that someone wants to hear about. Every new or changed
-- warning that reaches a watch (within its buffer, at or above its severity, of its types) raises an alert.
-- Like routes, a watch belongs to the account that made it.
CREATE TABLE watch (
    id                BIGSERIAL        PRIMARY KEY,
    owner             TEXT             NOT NULL,
    name              TEXT             NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    kind              TEXT             NOT NULL CHECK (kind IN ('AREA', 'ROUTE')),
    route_id          BIGINT           REFERENCES route (id) ON DELETE CASCADE,
    geom              geometry(Geometry, 4326),
    buffer_nm         DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (buffer_nm >= 0 AND buffer_nm <= 200),
    min_severity_rank SMALLINT         NOT NULL DEFAULT 0 CHECK (min_severity_rank BETWEEN 0 AND 5),
    types             TEXT[]           NOT NULL DEFAULT '{}',
    enabled           BOOLEAN          NOT NULL DEFAULT TRUE,
    created_at        TIMESTAMPTZ      NOT NULL DEFAULT now(),
    CONSTRAINT watch_target CHECK ((kind = 'AREA' AND geom IS NOT NULL) OR (kind = 'ROUTE' AND route_id IS NOT NULL))
);
CREATE INDEX watch_owner_idx ON watch (owner, created_at DESC);
CREATE INDEX watch_geom_idx ON watch USING GIST (geom);

-- One alert per watch, warning and revision of that warning: a later revision of the same warning alerts again.
CREATE TABLE alert (
    id               BIGSERIAL   PRIMARY KEY,
    watch_id         BIGINT      NOT NULL REFERENCES watch (id) ON DELETE CASCADE,
    warning_id       BIGINT      NOT NULL REFERENCES warning (id) ON DELETE CASCADE,
    warning_revision INTEGER     NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    seen_at          TIMESTAMPTZ,
    CONSTRAINT alert_once UNIQUE (watch_id, warning_id, warning_revision)
);
CREATE INDEX alert_watch_idx ON alert (watch_id, created_at DESC);
CREATE INDEX alert_unseen_idx ON alert (watch_id) WHERE seen_at IS NULL;

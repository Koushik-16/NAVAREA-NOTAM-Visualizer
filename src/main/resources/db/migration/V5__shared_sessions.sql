-- Signed-in sessions, kept in the database so that several application servers behind a load balancer
-- share them and a restart does not sign anyone out. They sit in the auth schema with the accounts,
-- out of reach of the read-only database view and GeoServer. Layout as Spring Session JDBC expects it.

CREATE TABLE auth.spring_session (
    primary_id            CHAR(36)     NOT NULL,
    session_id            CHAR(36)     NOT NULL,
    creation_time         BIGINT       NOT NULL,
    last_access_time      BIGINT       NOT NULL,
    max_inactive_interval INT          NOT NULL,
    expiry_time           BIGINT       NOT NULL,
    principal_name        VARCHAR(100),
    CONSTRAINT spring_session_pk PRIMARY KEY (primary_id)
);

CREATE UNIQUE INDEX spring_session_ix1 ON auth.spring_session (session_id);
CREATE INDEX spring_session_ix2 ON auth.spring_session (expiry_time);
CREATE INDEX spring_session_ix3 ON auth.spring_session (principal_name);

CREATE TABLE auth.spring_session_attributes (
    session_primary_id CHAR(36)     NOT NULL,
    attribute_name     VARCHAR(200) NOT NULL,
    attribute_bytes    BYTEA        NOT NULL,
    CONSTRAINT spring_session_attributes_pk PRIMARY KEY (session_primary_id, attribute_name),
    CONSTRAINT spring_session_attributes_fk FOREIGN KEY (session_primary_id)
        REFERENCES auth.spring_session (primary_id) ON DELETE CASCADE
);

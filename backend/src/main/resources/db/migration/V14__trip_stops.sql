CREATE TABLE trip_stops (
    trip_id uuid NOT NULL REFERENCES trips(id),
    ordinal integer NOT NULL CHECK (ordinal BETWEEN 1 AND 25),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 250),
    latitude double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    outcome text CHECK (outcome IN ('VISITED', 'SKIPPED')),
    resolved_at timestamptz,
    reason text,
    PRIMARY KEY (trip_id, ordinal),
    CHECK ((outcome IS NULL) = (resolved_at IS NULL)),
    CHECK ((outcome IS NOT DISTINCT FROM 'SKIPPED') = (reason IS NOT NULL)),
    CHECK (reason IS NULL OR length(btrim(reason)) BETWEEN 1 AND 500)
);

ALTER TABLE trips
    ADD COLUMN cancelled_at timestamptz CHECK (cancelled_at IS NULL OR (started_at IS NULL AND arrived_at IS NULL)),
    ADD COLUMN dispatch_version integer NOT NULL DEFAULT 0;

CREATE INDEX trips_dispatch_vehicle ON trips (organization_id, vehicle_id, planned_start)
    WHERE cancelled_at IS NULL AND arrived_at IS NULL;

CREATE TABLE trip_dispatch_changes (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL,
    trip_id uuid NOT NULL,
    actor text NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    action text NOT NULL CHECK (action IN ('CREATED', 'UPDATED', 'CANCELLED')),
    previous jsonb,
    current jsonb NOT NULL,
    FOREIGN KEY (organization_id, trip_id) REFERENCES trips (organization_id, id)
);
CREATE INDEX trip_dispatch_changes_by_trip ON trip_dispatch_changes (organization_id, trip_id, id DESC);

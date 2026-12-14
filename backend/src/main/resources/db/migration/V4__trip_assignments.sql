ALTER TABLE users ADD CONSTRAINT users_org_id UNIQUE (organization_id, id);
ALTER TABLE devices ADD CONSTRAINT devices_org_id UNIQUE (organization_id, id);

CREATE TABLE trips (
    id uuid PRIMARY KEY,
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    driver_user_id bigint NOT NULL,
    gps_device_id text,
    origin text NOT NULL,
    destination text NOT NULL,
    stops jsonb NOT NULL,
    instructions text NOT NULL,
    planned_start timestamptz NOT NULL,
    planned_arrival timestamptz NOT NULL CHECK (planned_arrival > planned_start),
    started_at timestamptz,
    arrived_at timestamptz CHECK (arrived_at >= started_at),
    FOREIGN KEY (organization_id, vehicle_id) REFERENCES vehicles (organization_id, id),
    FOREIGN KEY (organization_id, driver_user_id) REFERENCES users (organization_id, id),
    FOREIGN KEY (organization_id, gps_device_id) REFERENCES devices (organization_id, id)
);
CREATE INDEX trips_driver_schedule ON trips (organization_id, driver_user_id, planned_start);
CREATE UNIQUE INDEX trips_active_driver ON trips (organization_id, driver_user_id) WHERE started_at IS NOT NULL AND arrived_at IS NULL;
CREATE UNIQUE INDEX trips_active_vehicle ON trips (organization_id, vehicle_id) WHERE started_at IS NOT NULL AND arrived_at IS NULL;

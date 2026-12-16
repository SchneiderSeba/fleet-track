ALTER TABLE trips ADD CONSTRAINT trips_org_id UNIQUE (organization_id,id);

CREATE TABLE trip_efficiency_inputs (
    organization_id text NOT NULL,
    trip_id uuid NOT NULL,
    planned_km numeric(9,3) CHECK (planned_km >= 0),
    estimated_fuel_eur numeric(12,2) CHECK (estimated_fuel_eur >= 0),
    estimated_tolls_eur numeric(12,2) CHECK (estimated_tolls_eur >= 0),
    estimated_hourly_eur numeric(12,2) CHECK (estimated_hourly_eur >= 0),
    recorded_fuel_eur numeric(12,2) CHECK (recorded_fuel_eur >= 0),
    recorded_tolls_eur numeric(12,2) CHECK (recorded_tolls_eur >= 0),
    recorded_hourly_eur numeric(12,2) CHECK (recorded_hourly_eur >= 0),
    PRIMARY KEY (organization_id,trip_id),
    FOREIGN KEY (organization_id,trip_id) REFERENCES trips(organization_id,id) ON DELETE CASCADE
);

CREATE INDEX work_shifts_org_driver_start ON work_shifts (organization_id,user_id,started_at);

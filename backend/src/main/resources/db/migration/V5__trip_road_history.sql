ALTER TABLE trips
    ADD COLUMN vehicle_profile text CHECK (vehicle_profile IN ('CAR','VAN','TRUCK')),
    ADD COLUMN planned_route geometry(LineString,4326);

ALTER TABLE reconstruction_attempts
    ADD COLUMN road_profile text CHECK (road_profile IN ('CAR','VAN','TRUCK'));

CREATE INDEX trips_gps_window ON trips (gps_device_id, started_at, arrived_at) WHERE gps_device_id IS NOT NULL;

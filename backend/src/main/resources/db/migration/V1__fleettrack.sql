CREATE EXTENSION IF NOT EXISTS postgis;
CREATE TABLE organizations (id text PRIMARY KEY, name text NOT NULL);
CREATE TABLE users (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  organization_id text NOT NULL REFERENCES organizations,
  email text UNIQUE NOT NULL, password_hash text NOT NULL,
  role text NOT NULL CHECK (role IN ('ADMIN', 'OPERATOR'))
);
CREATE TABLE fleets (
  organization_id text NOT NULL REFERENCES organizations,
  id text NOT NULL, name text NOT NULL, PRIMARY KEY (organization_id, id)
);
CREATE TABLE drivers (
  organization_id text NOT NULL REFERENCES organizations,
  id text NOT NULL, name text NOT NULL, PRIMARY KEY (organization_id, id)
);
CREATE TABLE vehicles (
  organization_id text NOT NULL REFERENCES organizations,
  id text NOT NULL, name text NOT NULL, fleet_id text, driver_id text,
  PRIMARY KEY (organization_id, id),
  FOREIGN KEY (organization_id, fleet_id) REFERENCES fleets,
  FOREIGN KEY (organization_id, driver_id) REFERENCES drivers
);
CREATE TABLE devices (
  id text PRIMARY KEY, organization_id text NOT NULL REFERENCES organizations,
  vehicle_id text NOT NULL, UNIQUE(organization_id, vehicle_id),
  FOREIGN KEY (organization_id, vehicle_id) REFERENCES vehicles
);
CREATE TABLE telemetry_inbox (
  device_id text NOT NULL REFERENCES devices, event_id text NOT NULL,
  payload jsonb NOT NULL, delivered_at timestamptz NOT NULL DEFAULT now(),
  processed_at timestamptz, PRIMARY KEY(device_id, event_id)
);
CREATE INDEX telemetry_pending ON telemetry_inbox (delivered_at) WHERE processed_at IS NULL;
CREATE TABLE gps_positions (
  device_id text NOT NULL REFERENCES devices, event_id text NOT NULL,
  sequence bigint NOT NULL, recorded_at timestamptz NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  point geometry(Point,4326) NOT NULL, speed_kmh double precision NOT NULL,
  heading double precision NOT NULL, accuracy_meters double precision,
  altitude_meters double precision, provenance text NOT NULL
  CHECK (provenance IN ('CONFIRMED', 'RECOVERED')),
  PRIMARY KEY(device_id, event_id)
);
CREATE INDEX gps_by_time ON gps_positions(device_id, recorded_at DESC, sequence DESC);
CREATE INDEX gps_by_area ON gps_positions USING gist(point);
CREATE TABLE signal_events (
  device_id text NOT NULL REFERENCES devices, event_id text NOT NULL,
  recorded_at timestamptz NOT NULL, gps_status text NOT NULL,
  PRIMARY KEY(device_id, event_id)
);
CREATE INDEX signal_by_time ON signal_events(device_id, recorded_at DESC);
CREATE TABLE device_heartbeat (
  device_id text PRIMARY KEY REFERENCES devices,
  synced boolean NOT NULL, received_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE reconstruction_attempts (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  device_id text NOT NULL REFERENCES devices, start_at timestamptz NOT NULL,
  end_at timestamptz NOT NULL, status text NOT NULL, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), result jsonb
);
CREATE UNIQUE INDEX one_active_attempt ON reconstruction_attempts(device_id, start_at, end_at) WHERE active;
CREATE TABLE simulation_settings (
  organization_id text PRIMARY KEY REFERENCES organizations,
  options jsonb NOT NULL, updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE audit_logs (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  organization_id text NOT NULL REFERENCES organizations, actor text NOT NULL,
  action text NOT NULL, occurred_at timestamptz NOT NULL DEFAULT now()
);

-- New vehicle metadata and append-only maintenance/installation evidence.
-- Existing vehicles have no assumed technical data, mileage or service history.
CREATE TABLE vehicle_technical_profiles (
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    model_year integer CHECK (model_year BETWEEN 1886 AND 9999),
    vin varchar(32),
    fuel_type varchar(30),
    transmission varchar(40),
    engine varchar(80),
    consumption_lph numeric(8,3) CHECK (consumption_lph > 0),
    notes varchar(1000),
    PRIMARY KEY (organization_id,vehicle_id),
    FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id) ON DELETE CASCADE
);

CREATE TABLE vehicle_odometer_readings (
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    id uuid NOT NULL,
    reading_on date NOT NULL,
    kilometres numeric(12,3) NOT NULL CHECK (kilometres >= 0),
    note varchar(300) NOT NULL CHECK (length(btrim(note)) > 0),
    recorded_by bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id,id),
    UNIQUE (organization_id,vehicle_id,id),
    FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id),
    FOREIGN KEY (organization_id,recorded_by) REFERENCES users(organization_id,id)
);
CREATE INDEX vehicle_odometer_recent ON vehicle_odometer_readings(organization_id,vehicle_id,reading_on DESC,kilometres DESC,recorded_at DESC,id);

CREATE TABLE vehicle_installed_parts (
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    id uuid NOT NULL,
    installed_on date NOT NULL,
    name varchar(120) NOT NULL CHECK (length(btrim(name)) > 0),
    reference varchar(100),
    quantity numeric(12,3) NOT NULL CHECK (quantity > 0),
    unit varchar(30) NOT NULL CHECK (length(btrim(unit)) > 0),
    notes varchar(500),
    recorded_by bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id,id),
    FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id),
    FOREIGN KEY (organization_id,recorded_by) REFERENCES users(organization_id,id)
);
CREATE INDEX vehicle_parts_recent ON vehicle_installed_parts(organization_id,vehicle_id,installed_on DESC,recorded_at DESC,id);

CREATE TABLE vehicle_maintenance_plans (
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    title varchar(120) NOT NULL CHECK (length(btrim(title)) > 0),
    interval_days integer CHECK (interval_days BETWEEN 1 AND 3650),
    interval_km numeric(12,3) CHECK (interval_km > 0),
    next_due_on date,
    next_due_km numeric(12,3) CHECK (next_due_km >= 0),
    active boolean NOT NULL DEFAULT true,
    PRIMARY KEY (organization_id,id),
    UNIQUE (organization_id,vehicle_id,id),
    FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id),
    CHECK (num_nonnulls(interval_days,interval_km)>0),
    CHECK ((interval_days IS NULL)=(next_due_on IS NULL)),
    CHECK ((interval_km IS NULL)=(next_due_km IS NULL))
);
CREATE INDEX vehicle_maintenance_plans_vehicle ON vehicle_maintenance_plans(organization_id,vehicle_id,active,title);

CREATE TABLE vehicle_maintenance_completions (
    organization_id text NOT NULL,
    vehicle_id text NOT NULL,
    id uuid NOT NULL,
    plan_id uuid NOT NULL,
    plan_revision integer NOT NULL,
    title varchar(120) NOT NULL,
    completed_on date NOT NULL,
    odometer_km numeric(12,3),
    odometer_reading_id uuid,
    note varchar(500) NOT NULL CHECK (length(btrim(note)) > 0),
    recorded_by bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id,id),
    UNIQUE (organization_id,plan_id,plan_revision),
    FOREIGN KEY (organization_id,vehicle_id,plan_id) REFERENCES vehicle_maintenance_plans(organization_id,vehicle_id,id),
    FOREIGN KEY (organization_id,vehicle_id,odometer_reading_id) REFERENCES vehicle_odometer_readings(organization_id,vehicle_id,id),
    CHECK ((odometer_km IS NULL)=(odometer_reading_id IS NULL)),
    FOREIGN KEY (organization_id,recorded_by) REFERENCES users(organization_id,id)
);
CREATE INDEX vehicle_maintenance_recent ON vehicle_maintenance_completions(organization_id,vehicle_id,completed_on DESC,recorded_at DESC,id);

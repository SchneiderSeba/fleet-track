CREATE TABLE employee_profiles (
    organization_id text NOT NULL,
    user_id bigint NOT NULL,
    employee_number varchar(80),
    phone varchar(40),
    job_title varchar(100),
    employment_start date,
    PRIMARY KEY (organization_id, user_id),
    UNIQUE (organization_id, employee_number),
    FOREIGN KEY (organization_id, user_id) REFERENCES users (organization_id, id) ON DELETE CASCADE
);

ALTER TABLE vehicles
    ADD COLUMN registration varchar(32),
    ADD COLUMN make varchar(80),
    ADD COLUMN model varchar(80);
CREATE UNIQUE INDEX vehicles_registration ON vehicles (organization_id, registration)
    WHERE registration IS NOT NULL;

CREATE TABLE fleet_records (
    organization_id text NOT NULL,
    id uuid NOT NULL,
    user_id bigint,
    vehicle_id text,
    kind text NOT NULL CHECK (kind IN ('LICENSE', 'PERMIT', 'DOCUMENT')),
    title varchar(120) NOT NULL,
    reference varchar(100),
    expires_on date,
    file_name varchar(180),
    file_data bytea,
    PRIMARY KEY (organization_id, id),
    FOREIGN KEY (organization_id, user_id) REFERENCES users (organization_id, id),
    FOREIGN KEY (organization_id, vehicle_id) REFERENCES vehicles (organization_id, id),
    CHECK (num_nonnulls(user_id, vehicle_id) = 1),
    CHECK (kind <> 'LICENSE' OR user_id IS NOT NULL),
    CHECK ((file_name IS NULL) = (file_data IS NULL)),
    CHECK (file_data IS NULL OR octet_length(file_data) BETWEEN 1 AND 4194304)
);
CREATE INDEX fleet_records_employee ON fleet_records (organization_id, user_id) WHERE user_id IS NOT NULL;
CREATE INDEX fleet_records_vehicle ON fleet_records (organization_id, vehicle_id) WHERE vehicle_id IS NOT NULL;

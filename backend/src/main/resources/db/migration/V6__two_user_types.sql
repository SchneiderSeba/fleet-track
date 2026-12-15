ALTER TABLE users ADD COLUMN enabled boolean NOT NULL DEFAULT true;
ALTER TABLE users ADD COLUMN name text;

-- Preserve former operator accounts without granting them access as another role.
UPDATE users SET role='DRIVER',enabled=false WHERE role='OPERATOR';
ALTER TABLE users DROP CONSTRAINT users_role_check;
ALTER TABLE users ADD CONSTRAINT users_role_check CHECK (role IN ('ADMIN','DRIVER'));

ALTER TABLE drivers RENAME TO legacy_driver_directory;
ALTER TABLE vehicles RENAME COLUMN driver_id TO legacy_driver_id;
ALTER TABLE vehicles ADD COLUMN driver_user_id bigint;
ALTER TABLE vehicles ADD CONSTRAINT vehicle_driver_account_fk
    FOREIGN KEY (organization_id,driver_user_id) REFERENCES users (organization_id,id);
CREATE INDEX vehicles_driver_user ON vehicles (organization_id,driver_user_id)
    WHERE driver_user_id IS NOT NULL;

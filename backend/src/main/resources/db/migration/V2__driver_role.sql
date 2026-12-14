ALTER TABLE users DROP CONSTRAINT users_role_check;
ALTER TABLE users ADD CONSTRAINT users_role_check CHECK (role IN ('ADMIN', 'OPERATOR', 'DRIVER'));

UPDATE users
SET email = 'admin@fleettrack.local'
WHERE organization_id = 'demo' AND email = 'operator@fleettrack.local' AND role = 'ADMIN'
  AND NOT EXISTS (SELECT 1 FROM users WHERE lower(email) = 'admin@fleettrack.local');

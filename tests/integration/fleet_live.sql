-- Synthetic account only. Historical telemetry fixtures must not run in this job.
INSERT INTO organizations (id, name)
VALUES ('fleet-live-external', 'External live dashboard fixture');

INSERT INTO users (organization_id, email, password_hash, role)
VALUES ('fleet-live-external', 'external-admin@fleettrack.local',
    (SELECT password_hash FROM users WHERE organization_id = 'demo' AND email = 'admin@fleettrack.local'),
    'ADMIN');

INSERT INTO organizations VALUES ('integration-external', 'External organization fixture')
ON CONFLICT DO NOTHING;

INSERT INTO users (organization_id, email, password_hash, role)
SELECT 'integration-external', 'external-' || split_part(email, '@', 1) || '@fleettrack.local', password_hash, role
FROM users
WHERE organization_id='demo' AND email IN ('admin@fleettrack.local','driver@fleettrack.local')
ON CONFLICT (email) DO UPDATE SET password_hash=excluded.password_hash;

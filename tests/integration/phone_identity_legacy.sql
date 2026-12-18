-- Only for a disposable database initialized by the demo backend.
INSERT INTO users(organization_id,email,password_hash,role)
SELECT 'demo','legacy-tracker-identity@example.test',password_hash,'DRIVER'
FROM users WHERE organization_id='demo' AND email='driver@fleettrack.local'
ON CONFLICT(email) DO NOTHING;
INSERT INTO vehicles(organization_id,id,name) VALUES ('demo','phone-6588f097-1f73-3bcf-9e74-a69d25ce977d','Legacy test phone')
ON CONFLICT DO NOTHING;
INSERT INTO devices(id,organization_id,vehicle_id)
VALUES ('phone-6588f097-1f73-3bcf-9e74-a69d25ce977d','demo','phone-6588f097-1f73-3bcf-9e74-a69d25ce977d') ON CONFLICT DO NOTHING;
INSERT INTO vehicles(organization_id,id,name,driver_user_id)
SELECT 'demo','legacy-identity-vehicle','Legacy ID test vehicle',id FROM users WHERE email='legacy-tracker-identity@example.test'
ON CONFLICT DO NOTHING;
INSERT INTO phone_vehicle_links(device_id,organization_id,vehicle_id,driver_user_id,linked_at)
SELECT 'phone-6588f097-1f73-3bcf-9e74-a69d25ce977d','demo','legacy-identity-vehicle',id,now()-interval '1 minute'
FROM users WHERE email='legacy-tracker-identity@example.test' AND NOT EXISTS (
    SELECT 1 FROM phone_vehicle_links WHERE device_id='phone-6588f097-1f73-3bcf-9e74-a69d25ce977d');

INSERT INTO simulation_settings (organization_id, options)
SELECT id, '{"state":"stopped","vehicles":3,"cleanupToken":"retire-demo-v3"}'::jsonb
FROM organizations WHERE id='demo'
ON CONFLICT (organization_id) DO UPDATE SET
    options=simulation_settings.options || excluded.options, updated_at=now();

CREATE TEMP TABLE retired_demo_devices ON COMMIT DROP AS
SELECT d.id, d.vehicle_id
FROM devices d
JOIN vehicles v ON v.organization_id=d.organization_id AND v.id=d.vehicle_id
WHERE d.organization_id='demo' AND d.id=d.vehicle_id
  AND d.id ~ '^sim-[0-9]{3}$' AND v.name ~ '^Dublin shuttle [0-9]+$';

DELETE FROM telemetry_inbox WHERE device_id IN (SELECT id FROM retired_demo_devices);
DELETE FROM gps_positions WHERE device_id IN (SELECT id FROM retired_demo_devices);
DELETE FROM signal_events WHERE device_id IN (SELECT id FROM retired_demo_devices);
DELETE FROM device_heartbeat WHERE device_id IN (SELECT id FROM retired_demo_devices);
DELETE FROM reconstruction_attempts WHERE device_id IN (SELECT id FROM retired_demo_devices);
DELETE FROM devices WHERE id IN (SELECT id FROM retired_demo_devices);
DELETE FROM vehicles WHERE organization_id='demo' AND id IN (SELECT vehicle_id FROM retired_demo_devices);

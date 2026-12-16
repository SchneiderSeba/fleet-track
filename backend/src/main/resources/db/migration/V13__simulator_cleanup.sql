-- Registry written by the simulator's authenticated registration endpoint.
-- Rows survive deletion as a fence against late callbacks from an old run.
CREATE TABLE simulator_slots (
    device_id text PRIMARY KEY CHECK (device_id ~ '^sim-[0-9]{3}$'),
    generation uuid NOT NULL DEFAULT gen_random_uuid(),
    retiring_generation uuid,
    retiring_legacy boolean NOT NULL DEFAULT false,
    state text NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE','PENDING','RETIRED')),
    accept_legacy boolean NOT NULL DEFAULT false
);

-- Adopt only the unmodified legacy tuples produced by the old simulator.
-- Manual creation/edits were audited. Ambiguous assets are intentionally left alone.
INSERT INTO simulator_slots (device_id,accept_legacy)
SELECT d.id,true FROM devices d
JOIN vehicles v ON v.organization_id=d.organization_id AND v.id=d.vehicle_id
WHERE d.organization_id='demo' AND d.id=d.vehicle_id AND d.id ~ '^sim-[0-9]{3}$'
  AND v.name='Dublin shuttle '||regexp_replace(substr(d.id,5),'^0([0-9]{2})$','\1')
  AND v.fleet_id='dublin'
  AND num_nonnulls(v.driver_user_id,v.legacy_driver_id,v.registration,v.make,v.model)=0
  AND NOT EXISTS (SELECT 1 FROM audit_logs a WHERE a.organization_id='demo'
    AND a.action IN ('save:vehicles:'||v.id,'save:devices:'||d.id))
  AND NOT EXISTS (SELECT 1 FROM phone_vehicle_links l WHERE l.organization_id='demo'
    AND (l.vehicle_id=v.id OR l.device_id=d.id));

INSERT INTO vehicles (organization_id,id,name) VALUES ('demo','sim-999','Road geometry fixture')
ON CONFLICT DO NOTHING;
INSERT INTO devices (id,organization_id,vehicle_id) VALUES ('sim-999','demo','sim-999')
ON CONFLICT DO NOTHING;
DELETE FROM gps_positions WHERE device_id='sim-999' AND event_id IN ('test-trace-1','test-trace-2');
DELETE FROM telemetry_inbox WHERE device_id='sim-999' AND event_id IN ('test-trace-1','test-trace-2');

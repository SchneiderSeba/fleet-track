INSERT INTO organizations VALUES ('integration-external', 'External organization fixture')
ON CONFLICT DO NOTHING;

INSERT INTO users (organization_id, email, password_hash, role)
SELECT 'integration-external', 'external-' || split_part(email, '@', 1) || '@fleettrack.local', password_hash, role
FROM users
WHERE organization_id='demo' AND email IN ('admin@fleettrack.local','driver@fleettrack.local')
ON CONFLICT (email) DO UPDATE SET password_hash=excluded.password_hash;

INSERT INTO vehicles (organization_id,id,name) VALUES ('demo','history-fixture','History fixture')
ON CONFLICT DO NOTHING;
INSERT INTO devices (id,organization_id,vehicle_id) VALUES ('history-fixture','demo','history-fixture')
ON CONFLICT DO NOTHING;

INSERT INTO trips (id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,
    stops,instructions,planned_start,planned_arrival,started_at,arrived_at)
SELECT '7467a74f-1169-4906-a2a5-9a361bf9da1f','demo','history-fixture',id,'history-fixture',
    'Fixture start','Fixture end','[]','',now()-interval '4 minutes',now()-interval '2 minutes',
    now()-interval '4 minutes',now()-interval '2 minutes'
FROM users WHERE organization_id='demo' AND email='driver@fleettrack.local'
ON CONFLICT DO NOTHING;

INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
SELECT 'history-fixture','history-' || elapsed,elapsed,t.started_at+make_interval(secs => elapsed),
    ST_SetSRID(ST_MakePoint(-6.26 + CASE WHEN elapsed>=105 THEN elapsed * .00001 ELSE 0 END,53.35),4326),
    CASE WHEN elapsed>=105 THEN 30 ELSE 0 END,0,'CONFIRMED'
FROM trips t CROSS JOIN unnest(ARRAY[0,20,40,60,105,120]) AS elapsed
WHERE t.id='7467a74f-1169-4906-a2a5-9a361bf9da1f'
ON CONFLICT DO NOTHING;

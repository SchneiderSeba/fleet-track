-- Disposable integration data only. Restart the test stack before reusing this fixture.
INSERT INTO vehicles (organization_id,id,name) VALUES ('demo','replay-fixture','Replay synthetic vehicle');
INSERT INTO devices (id,organization_id,vehicle_id) VALUES ('replay-fixture','demo','replay-fixture');

INSERT INTO trips (id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at,vehicle_profile)
SELECT 'ab765063-ff37-4821-8f72-2e29580bb2bf','demo','replay-fixture',id,'replay-fixture','Replay start',
    'Replay finish','[]','',start_at,start_at+interval '2 minutes',start_at,start_at+interval '2 minutes','CAR'
FROM users CROSS JOIN (SELECT date_trunc('second',now())-interval '10 minutes' AS start_at) clock
WHERE organization_id='demo' AND email='driver@fleettrack.local';

INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
SELECT t.gps_device_id,'replay-fix-'||fix.sec,fix.sec,t.started_at+make_interval(secs=>fix.sec),
    ST_SetSRID(ST_MakePoint(fix.lon,53.35),4326),25,90,'CONFIRMED'
FROM trips t CROSS JOIN (VALUES (0,-6.27),(60,-6.266),(120,-6.264)) fix(sec,lon)
WHERE t.id='ab765063-ff37-4821-8f72-2e29580bb2bf';

INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status,result,road_profile)
SELECT gps_device_id,started_at,started_at+interval '1 minute','RECONSTRUCTED',
    '{"vehicleProfile":"CAR","qualityScore":0.83,"explanation":"The road match passed the geometry checks.","positions":[{"latitude":53.35,"longitude":-6.27},{"latitude":53.3502,"longitude":-6.268},{"latitude":53.35,"longitude":-6.266}]}'::jsonb,
    'CAR' FROM trips WHERE id='ab765063-ff37-4821-8f72-2e29580bb2bf';
INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status,result,road_profile)
SELECT gps_device_id,started_at+interval '1 minute',arrived_at,'UNKNOWN',
    '{"vehicleProfile":"CAR","positions":[],"warnings":["Ambiguous road paths: multiple plausible routes connect the GPS anchors"]}'::jsonb,
    'CAR' FROM trips WHERE id='ab765063-ff37-4821-8f72-2e29580bb2bf';

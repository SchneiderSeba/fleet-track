-- Disposable integration data only. Use a single synthetic vehicle/device with three nonoverlapping trips.
INSERT INTO vehicles(organization_id,id,name) VALUES ('demo','efficiency-fixture','Efficiency fixture') ON CONFLICT DO NOTHING;
INSERT INTO devices(id,organization_id,vehicle_id) VALUES ('efficiency-fixture','demo','efficiency-fixture') ON CONFLICT DO NOTHING;

WITH seeds (id,start_at,arrive_at) AS (
    VALUES ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,'2025-01-15 10:00:00+00'::timestamptz,'2025-01-15 10:01:30+00'::timestamptz),
           ('b85aaf1b-05a6-4675-8737-2e93e00bcd02'::uuid,'2025-01-16 10:00:00+00'::timestamptz,'2025-01-16 10:01:30+00'::timestamptz),
           ('b85aaf1b-05a6-4675-8737-2e93e00bcd03'::uuid,'2025-01-17 10:00:00+00'::timestamptz,NULL::timestamptz)
)
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at,planned_route)
SELECT s.id,'demo','efficiency-fixture',u.id,CASE WHEN s.arrive_at IS NOT NULL THEN 'efficiency-fixture' END,
    'Test origin','Test destination','["Planned stop"]','',s.start_at,s.start_at+interval '1 hour',
    CASE WHEN s.arrive_at IS NOT NULL THEN s.start_at END,s.arrive_at,ST_GeomFromText('LINESTRING(-6.26 53.35,-6.25 53.35)',4326)
FROM seeds s CROSS JOIN users u WHERE u.organization_id='demo' AND u.email='driver@fleettrack.local'
ON CONFLICT DO NOTHING;

INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance)
SELECT 'efficiency-fixture',t.id::text || ':' || fix.second,fix.second,t.started_at+make_interval(secs=>fix.second),
    ST_SetSRID(ST_MakePoint(fix.lon,53.35),4326),fix.speed,0,'CONFIRMED'
FROM trips t CROSS JOIN (VALUES
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,0,-6.260,0),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,30,-6.260,0),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,60,-6.260,0),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,90,-6.259,25),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd02'::uuid,0,-6.260,25),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd02'::uuid,20,-6.259,25),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd02'::uuid,90,-6.200,25)
) AS fix(id,second,lon,speed) WHERE fix.id=t.id ON CONFLICT DO NOTHING;

INSERT INTO work_shifts(id,organization_id,user_id,started_at,ended_at)
SELECT v.row_id,'demo',t.driver_user_id,t.started_at+make_interval(secs=>v.from_sec),
    t.started_at+make_interval(secs=>v.to_sec)
FROM trips t CROSS JOIN (VALUES
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,'b85aaf1b-05a6-4675-8737-2e93e00bce01'::uuid,-30,45),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01'::uuid,'b85aaf1b-05a6-4675-8737-2e93e00bce02'::uuid,30,85),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd02'::uuid,'b85aaf1b-05a6-4675-8737-2e93e00bce03'::uuid,0,90)
) AS v(trip_id,row_id,from_sec,to_sec) WHERE v.trip_id=t.id ON CONFLICT DO NOTHING;

-- A reconstructed gap must never become part of the measured distance or the recorded €/km.
UPDATE trips SET vehicle_profile='VAN' WHERE id='b85aaf1b-05a6-4675-8737-2e93e00bcd02';
INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status,result,road_profile)
SELECT gps_device_id,started_at+interval '20 seconds',arrived_at,'RECONSTRUCTED',
    '{"vehicleProfile":"VAN","positions":[{"latitude":53.35,"longitude":-6.259},{"latitude":53.35,"longitude":-6.200}]}'::jsonb,
    'VAN'
FROM trips WHERE id='b85aaf1b-05a6-4675-8737-2e93e00bcd02'
ON CONFLICT DO NOTHING;

-- One ongoing synthetic trip for the driver's schedule progress display.
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at)
SELECT 'b85aaf1b-05a6-4675-8737-2e93e00bcd04','demo','efficiency-fixture',id,
    'Test origin','Test destination','[]','',now()-interval '20 minutes',now()+interval '40 minutes',
    now()-interval '20 minutes'
FROM users WHERE organization_id='demo' AND email='driver@fleettrack.local'
ON CONFLICT DO NOTHING;

-- Complete trip: no legacy notes, three structured visits, two confirmations,
-- and one unrelated physical GPS stop. Partial trip retains legacy notes only.
UPDATE trips SET stops='[]' WHERE id='b85aaf1b-05a6-4675-8737-2e93e00bcd01';
INSERT INTO trip_stops(trip_id,ordinal,name,latitude,longitude,outcome,resolved_at,reason) VALUES
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01',1,'Visit one',53.35,-6.26,'VISITED','2025-01-15 10:00:15+00',NULL),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01',2,'Visit two',53.35,-6.26,'VISITED','2025-01-15 10:00:30+00',NULL),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd01',3,'Visit three',53.35,-6.26,'SKIPPED','2025-01-15 10:01:00+00','Closed'),
    ('b85aaf1b-05a6-4675-8737-2e93e00bcd03',1,'Future visit',53.35,-6.26,NULL,NULL,NULL)
ON CONFLICT DO NOTHING;

-- Real GPS zero and unmeasured speed must not share the same interpretation.
INSERT INTO trips(id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,arrived_at)
SELECT 'b85aaf1b-05a6-4675-8737-2e93e00bcd05','demo','efficiency-fixture',id,'efficiency-fixture',
    'Motion origin','Motion destination','[]','','2025-01-18 10:00:00+00','2025-01-18 11:00:00+00',
    '2025-01-18 10:00:00+00','2025-01-18 10:01:45+00'
FROM users WHERE organization_id='demo' AND email='driver@fleettrack.local'
ON CONFLICT DO NOTHING;

INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,point,speed_kmh,heading,provenance,speed_measured)
SELECT 'efficiency-fixture','motion:'||fix.second,fix.second,t.started_at+make_interval(secs=>fix.second),
    ST_SetSRID(ST_MakePoint(fix.lon,53.35),4326),fix.speed,0,'CONFIRMED',fix.measured
FROM trips t CROSS JOIN (VALUES
    (0,-6.260,0,true),(10,-6.2598,20,true),(20,-6.2596,20,true),(30,-6.2594,0,false),
    (40,-6.2592,0,true),(50,-6.2592,0,true),(65,-6.2588,20,true),(105,-6.2578,20,true)
) fix(second,lon,speed,measured)
WHERE t.id='b85aaf1b-05a6-4675-8737-2e93e00bcd05'
ON CONFLICT DO NOTHING;

INSERT INTO work_shifts(id,organization_id,user_id,started_at,ended_at,closure_received_at)
SELECT 'b85aaf1b-05a6-4675-8737-2e93e00bce10','demo',id,'2025-01-19 07:00:00+00',
    '2025-01-20 01:00:00+00','2025-01-20 01:20:00+00'
FROM users WHERE organization_id='demo' AND email='driver@fleettrack.local' ON CONFLICT DO NOTHING;

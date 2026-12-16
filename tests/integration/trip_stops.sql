-- Use only against a disposable database, then run trip_stops.py.
INSERT INTO vehicles (organization_id,id,name) VALUES ('demo','stops-fixture','Stops synthetic vehicle');
INSERT INTO devices (id,organization_id,vehicle_id) VALUES ('stops-fixture','demo','stops-fixture');
INSERT INTO trips (id,organization_id,vehicle_id,driver_user_id,gps_device_id,origin,destination,stops,instructions,
    planned_start,planned_arrival,started_at,vehicle_profile,planned_route)
SELECT scenario.id::uuid,'demo','stops-fixture',u.id,'stops-fixture','Start','Finish','[]','',
    now()-interval '10 minutes',now()+interval '10 minutes',
    CASE WHEN scenario.active THEN now()-interval '10 minutes' END,'CAR',
    ST_GeomFromText('LINESTRING(-6.27 53.35,-6.25 53.35)',4326)
FROM users u CROSS JOIN (VALUES ('ab765063-ff37-4821-8f72-2e29580bb2bf',true),
    ('ab765063-ff37-4821-8f72-2e29580bb2be',false)) scenario(id,active)
WHERE organization_id='demo' AND email='driver@fleettrack.local';
INSERT INTO trip_stops(trip_id,ordinal,name,latitude,longitude) VALUES
    ('ab765063-ff37-4821-8f72-2e29580bb2bf',1,'Near the vehicle',53.35,-6.2688),
    ('ab765063-ff37-4821-8f72-2e29580bb2bf',2,'Second stop',53.35,-6.26);

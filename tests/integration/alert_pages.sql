-- Synthetic fixtures; run only on a fresh isolated database with the scan paused.
INSERT INTO organizations (id,name) VALUES ('alert-other','Other alert fixture');
INSERT INTO users (organization_id,email,password_hash,role)
VALUES ('alert-other','alerts-external@fleettrack.local',
  (SELECT password_hash FROM users WHERE organization_id='demo' AND email='admin@fleettrack.local'),'ADMIN');

INSERT INTO operational_incidents(id,organization_id,kind,subject_key,device_id,vehicle_id,vehicle_name,opened_at,closed_at,closed_reason)
SELECT ('f0000000-0000-4000-8000-'||lpad(n::text,12,'0'))::uuid,
  'demo','OFFLINE','fixture-'||n,'fixture-'||n,'fixture-'||n,'fixture',
  '2026-01-01 10:00:00.123456+00',CASE WHEN n>205 THEN '2026-01-01 11:00:00+00'::timestamptz END,
  CASE WHEN n>205 THEN 'RECOVERED' END
FROM generate_series(1,208) n;
INSERT INTO operational_incidents(organization_id,kind,subject_key,device_id,vehicle_id,vehicle_name,opened_at)
VALUES ('alert-other','OFFLINE','other','other','other','Other',now());

INSERT INTO inventory_alerts(id,organization_id,item_id,item_name,quantity,minimum_stock,opened_at,closed_at)
SELECT ('e0000000-0000-4000-8000-'||lpad(n::text,12,'0'))::uuid,
  'demo',n,'Synthetic '||n,0,1,'2026-01-01 10:00:00.123456+00',
  CASE WHEN n>205 THEN '2026-01-01 11:00:00+00'::timestamptz END
FROM generate_series(1,208) n;
INSERT INTO inventory_alerts(organization_id,item_id,item_name,quantity,minimum_stock,opened_at)
VALUES ('alert-other',1,'Other',0,1,now());

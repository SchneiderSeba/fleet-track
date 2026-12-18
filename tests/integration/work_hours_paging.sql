-- Synthetic fixtures. Load only on a disposable DB, after the backend migrations.
INSERT INTO users(organization_id,email,password_hash,role)
SELECT organization_id,'paging-driver@fleettrack.local',password_hash,'DRIVER'
FROM users WHERE email='driver@fleettrack.local' ON CONFLICT (email) DO UPDATE SET password_hash=excluded.password_hash;

INSERT INTO work_shifts(id,organization_id,user_id,started_at,ended_at)
SELECT ('aef01960-11e1-4c55-8188-'||lpad(i::text,12,'0'))::uuid,u.organization_id,u.id,
       '2025-02-01 10:00:00.123456+00'::timestamptz+make_interval(hours=>i/2),
       '2025-02-01 10:07:00.123456+00'::timestamptz+make_interval(hours=>i/2)
FROM generate_series(1,205) i CROSS JOIN users u WHERE u.email='paging-driver@fleettrack.local'
ON CONFLICT DO NOTHING;

INSERT INTO work_pulses(shift_id,recorded_at)
SELECT id,started_at+interval '30 seconds' FROM work_shifts
WHERE id='aef01960-11e1-4c55-8188-000000000205'
ON CONFLICT DO NOTHING;

INSERT INTO work_corrections(shift_id,actor_id,reason,old_start,old_end,new_start,new_end)
SELECT s.id,u.id,'Paging fixture',s.started_at-interval '1 minute',s.ended_at,s.started_at,s.ended_at
FROM work_shifts s JOIN users u ON u.organization_id=s.organization_id AND u.email='admin@fleettrack.local'
WHERE s.id='aef01960-11e1-4c55-8188-000000000205'
  AND NOT EXISTS (SELECT 1 FROM work_corrections WHERE shift_id=s.id AND reason='Paging fixture');

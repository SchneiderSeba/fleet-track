-- An interrupted trip is finished operationally, but never fabricates an arrival.
ALTER TABLE trips
 ADD COLUMN interrupted_at timestamptz,
 ADD COLUMN interruption_reason text,
 ADD COLUMN interruption_actor_id bigint,
 ADD CONSTRAINT trip_interruption_integrity CHECK (
   (interrupted_at IS NULL AND interruption_reason IS NULL AND interruption_actor_id IS NULL)
   OR (interrupted_at IS NOT NULL AND started_at IS NOT NULL AND interrupted_at>=started_at
       AND arrived_at IS NULL AND cancelled_at IS NULL AND interruption_actor_id IS NOT NULL
       AND interruption_reason IS NOT NULL AND length(btrim(interruption_reason)) BETWEEN 1 AND 500)
 ),
 ADD FOREIGN KEY (organization_id,interruption_actor_id) REFERENCES users(organization_id,id);

ALTER TABLE trip_dispatch_changes DROP CONSTRAINT trip_dispatch_changes_action_check;
ALTER TABLE trip_dispatch_changes ADD CONSTRAINT trip_dispatch_changes_action_check
 CHECK (action IN ('CREATED','UPDATED','CANCELLED','INTERRUPTED'));

-- Replace both active uniqueness constraints and the associated partial indexes.
DROP INDEX trips_active_driver;
DROP INDEX trips_active_vehicle;
DROP INDEX trips_active_dispatch;
DROP INDEX trips_dispatch_vehicle;
DROP INDEX trips_closed_gps_window;
CREATE UNIQUE INDEX trips_active_driver ON trips(organization_id,driver_user_id)
 WHERE started_at IS NOT NULL AND arrived_at IS NULL AND interrupted_at IS NULL;
CREATE UNIQUE INDEX trips_active_vehicle ON trips(organization_id,vehicle_id)
 WHERE started_at IS NOT NULL AND arrived_at IS NULL AND interrupted_at IS NULL;
CREATE INDEX trips_active_dispatch ON trips(organization_id,planned_start DESC,id DESC)
 WHERE started_at IS NOT NULL AND arrived_at IS NULL AND cancelled_at IS NULL AND interrupted_at IS NULL;
CREATE INDEX trips_dispatch_vehicle ON trips(organization_id,vehicle_id,planned_start)
 WHERE cancelled_at IS NULL AND arrived_at IS NULL AND interrupted_at IS NULL;
CREATE INDEX trips_closed_gps_window ON trips(gps_device_id,(coalesce(arrived_at,interrupted_at)),started_at)
 WHERE coalesce(arrived_at,interrupted_at) IS NOT NULL AND gps_device_id IS NOT NULL;

-- Keep closed-history revisions responsive to late, in-window evidence, and
-- end incident monitoring/reconstruction eligibility without pretending arrival.

CREATE OR REPLACE FUNCTION bump_closed_history_for_fix() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.gps_device_id=NEW.device_id
      AND coalesce(t.arrived_at,t.interrupted_at)>=NEW.recorded_at AND t.started_at<=NEW.recorded_at
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION bump_closed_history_for_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' AND ROW(NEW.status,NEW.active,NEW.result,NEW.road_profile)
        IS NOT DISTINCT FROM ROW(OLD.status,OLD.active,OLD.result,OLD.road_profile) THEN RETURN NEW; END IF;
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.gps_device_id=NEW.device_id
      AND coalesce(t.arrived_at,t.interrupted_at)>=NEW.end_at AND t.started_at<=NEW.start_at
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION bump_closed_history_for_trip_details() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    trip uuid := CASE WHEN TG_OP='DELETE' THEN OLD.trip_id ELSE NEW.trip_id END;
    organization text;
BEGIN
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.id=trip AND coalesce(t.arrived_at,t.interrupted_at) IS NOT NULL
    ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    IF FOUND AND TG_TABLE_NAME='trip_efficiency_inputs' THEN
        SELECT organization_id INTO organization FROM trips WHERE id=trip;
        PERFORM mark_fleet_change(organization,'history');
    END IF;
    RETURN NULL;
END $$;

CREATE OR REPLACE FUNCTION bump_closed_history_for_work() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    organization text := CASE WHEN TG_OP='DELETE' THEN OLD.organization_id ELSE NEW.organization_id END;
    employee bigint := CASE WHEN TG_OP='DELETE' THEN OLD.user_id ELSE NEW.user_id END;
BEGIN
    IF TG_OP='UPDATE' AND ROW(NEW.started_at,NEW.ended_at)
        IS NOT DISTINCT FROM ROW(OLD.started_at,OLD.ended_at) THEN RETURN NULL; END IF;
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t
    WHERE t.organization_id=organization AND t.driver_user_id=employee AND coalesce(t.arrived_at,t.interrupted_at) IS NOT NULL
      AND ((TG_OP<>'INSERT' AND OLD.started_at<coalesce(t.arrived_at,t.interrupted_at) AND coalesce(OLD.ended_at,'infinity')>t.started_at)
        OR (TG_OP<>'DELETE' AND NEW.started_at<coalesce(t.arrived_at,t.interrupted_at) AND coalesce(NEW.ended_at,'infinity')>t.started_at))
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    IF FOUND THEN PERFORM mark_fleet_change(organization,'history'); END IF;
    RETURN NULL;
END $$;

CREATE OR REPLACE FUNCTION evaluate_operational_incidents(at_time timestamptz) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    -- A single short reconciliation may run at a time, including across replicas.
    IF NOT pg_try_advisory_xact_lock(60416,16) THEN RETURN; END IF;
    WITH active_trip AS MATERIALIZED (
        SELECT DISTINCT ON (organization_id,gps_device_id)
            id,organization_id,gps_device_id,vehicle_id,started_at,planned_route
        FROM trips WHERE started_at IS NOT NULL AND arrived_at IS NULL AND cancelled_at IS NULL AND interrupted_at IS NULL
          AND gps_device_id IS NOT NULL
        ORDER BY organization_id,gps_device_id,started_at DESC,id
    ), watch AS MATERIALIZED (
        SELECT d.id AS device_id,d.organization_id,v.id AS vehicle_id,v.name,t.id AS trip_id,
            h.received_at AS heartbeat,p.recorded_at AS fix_at,
            greatest(h.received_at,least(p.recorded_at,p.received_at)) AS last_contact,
            coalesce(r.offline_seconds,45) AS offline_secs,coalesce(r.gps_loss_seconds,15) AS gps_secs,
            coalesce(r.deviation_meters,100) AS radius,coalesce(r.deviation_seconds,30) AS deviation_secs,
            coalesce(l.linked_at,CASE WHEN d.id LIKE 'phone-%' THEN t.started_at END) AS active_since
        FROM devices d
        LEFT JOIN phone_vehicle_links l ON l.organization_id=d.organization_id AND l.device_id=d.id AND l.unlinked_at IS NULL
        LEFT JOIN active_trip t ON t.organization_id=d.organization_id AND t.gps_device_id=d.id
        JOIN vehicles v ON v.organization_id=d.organization_id AND v.id=coalesce(t.vehicle_id,l.vehicle_id,d.vehicle_id)
        LEFT JOIN operational_alert_rules r ON r.organization_id=d.organization_id
        LEFT JOIN simulator_slots sim ON d.organization_id='demo' AND sim.device_id=d.id
        LEFT JOIN simulation_settings settings ON settings.organization_id=d.organization_id
        LEFT JOIN device_heartbeat h ON h.device_id=d.id AND h.received_at<=at_time
          AND (l.linked_at IS NULL OR h.received_at>=l.linked_at)
        LEFT JOIN LATERAL (
          SELECT p.recorded_at,p.received_at FROM gps_positions p
          WHERE p.device_id=d.id AND p.recorded_at<=at_time
            AND (l.linked_at IS NULL OR p.recorded_at>=l.linked_at AND p.received_at>=l.linked_at)
          ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 1
        ) p ON true
        WHERE (sim.device_id IS NOT NULL AND sim.state='ACTIVE'
                AND coalesce(settings.options->>'state','running')='running'
                AND right(sim.device_id,3)::int <= CASE WHEN settings.options->>'vehicles' ~ '^[0-9]{1,3}$'
                  THEN (settings.options->>'vehicles')::int ELSE 3 END)
           OR (sim.device_id IS NULL AND (d.id NOT LIKE 'phone-%' OR t.id IS NOT NULL
                OR EXISTS (SELECT 1 FROM work_shifts w
                    WHERE w.organization_id=d.organization_id AND w.user_id=l.driver_user_id AND w.ended_at IS NULL)))
    ), connectivity AS MATERIALIZED (
        SELECT *,last_contact>at_time-make_interval(secs=>offline_secs) AS live
        FROM watch
    ), signal_snapshot AS MATERIALIZED (
        SELECT w.*,s.recorded_at AS signal_at,s.gps_status
        FROM connectivity w
        LEFT JOIN LATERAL (
          SELECT recorded_at,gps_status FROM signal_events
          WHERE device_id=w.device_id AND recorded_at<=at_time
            AND (w.active_since IS NULL OR recorded_at>=w.active_since)
          ORDER BY recorded_at DESC,event_id DESC LIMIT 1
        ) s ON true
    ), device_observations AS (
        SELECT w.organization_id,k.kind,w.device_id AS subject_key,
               w.device_id,w.vehicle_id,w.name,w.trip_id,w.fix_at,
               CASE WHEN k.kind='OFFLINE' THEN
                      CASE WHEN w.live THEN 'GOOD' WHEN w.last_contact IS NOT NULL THEN 'BAD' ELSE 'UNKNOWN' END
                    WHEN NOT coalesce(w.live,false) THEN 'UNKNOWN'
                    WHEN w.gps_status='VALID' OR w.fix_at>w.signal_at OR (w.signal_at IS NULL AND w.fix_at IS NOT NULL) THEN 'GOOD'
                    WHEN w.gps_status='LOST' AND loss.first_at<=at_time-make_interval(secs=>gps_secs) THEN 'BAD'
                    ELSE 'UNKNOWN' END AS state
        FROM signal_snapshot w
        LEFT JOIN LATERAL (
          SELECT min(recorded_at) AS first_at FROM signal_events
          WHERE w.gps_status='LOST' AND device_id=w.device_id AND gps_status='LOST'
            AND recorded_at>greatest(w.fix_at,w.active_since,(
                SELECT recorded_at FROM signal_events
                WHERE device_id=w.device_id AND recorded_at<w.signal_at AND gps_status<>'LOST'
                ORDER BY recorded_at DESC LIMIT 1
            ),'-infinity'::timestamptz) AND recorded_at<=w.signal_at
        ) loss ON true
        CROSS JOIN (VALUES ('OFFLINE'),('GPS_LOST')) k(kind)
    ), route_observations AS (
        SELECT w.organization_id,'OFF_ROUTE' AS kind,t.id::text AS subject_key,
               w.device_id,w.vehicle_id,w.name,t.id AS trip_id,w.fix_at,
               CASE WHEN w.gps_status='LOST' AND w.signal_at>=samples.last_at THEN 'UNKNOWN'
                    WHEN w.live AND samples.last_at>at_time-interval '30 seconds' AND samples.on_route THEN 'GOOD'
                    WHEN w.live AND samples.last_at>at_time-interval '30 seconds'
                      AND samples.last_at-samples.off_since>=make_interval(secs=>w.deviation_secs)
                      THEN 'BAD'
                    ELSE 'UNKNOWN' END AS state
        FROM signal_snapshot w JOIN active_trip t ON t.id=w.trip_id
        LEFT JOIN LATERAL (
            WITH points AS (
                SELECT p.recorded_at,p.sequence,coalesce(p.accuracy_meters,0) AS accuracy,
                       ST_Distance(p.point::geography,t.planned_route::geography) AS distance,
                       lag(p.recorded_at) OVER (ORDER BY p.recorded_at DESC,p.sequence DESC) - p.recorded_at AS gap
                FROM gps_positions p
                WHERE t.planned_route IS NOT NULL AND NOT ST_IsEmpty(t.planned_route)
                  AND p.device_id=w.device_id AND p.recorded_at>=t.started_at
                  AND p.recorded_at BETWEEN at_time-make_interval(secs=>w.deviation_secs+60) AND at_time
                ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 400
            ), runs AS (
                SELECT *,sum(CASE WHEN accuracy>100 OR distance<=w.radius+accuracy
                                  OR gap>interval '30 seconds' THEN 1 ELSE 0 END)
                         OVER (ORDER BY recorded_at DESC,sequence DESC ROWS UNBOUNDED PRECEDING) AS breaks
                FROM points
            ), latest AS (SELECT * FROM runs ORDER BY recorded_at DESC,sequence DESC LIMIT 1)
            SELECT latest.recorded_at AS last_at,latest.distance<=w.radius AND latest.accuracy<=100 AS on_route,
                   (SELECT min(recorded_at) FROM runs WHERE breaks=0) AS off_since
            FROM latest
        ) samples ON true WHERE t.planned_route IS NOT NULL
    ), observed AS MATERIALIZED (
        SELECT * FROM device_observations UNION ALL SELECT * FROM route_observations
    ), closed AS (
        UPDATE operational_incidents i
        SET closed_at=at_time, closed_reason=CASE WHEN o.state='GOOD' THEN 'RECOVERED' ELSE 'MONITORING_ENDED' END,
            last_valid_at=greatest(i.last_valid_at,o.fix_at)
        FROM operational_incidents target LEFT JOIN observed o
            ON o.organization_id=target.organization_id AND o.kind=target.kind AND o.subject_key=target.subject_key
        WHERE target.closed_at IS NULL AND i.id=target.id AND (o.state='GOOD' OR o.state IS NULL)
    )
    INSERT INTO operational_incidents(organization_id,kind,subject_key,device_id,vehicle_id,vehicle_name,trip_id,opened_at,last_valid_at)
    SELECT organization_id,kind,subject_key,device_id,vehicle_id,name,trip_id,at_time,fix_at
    FROM observed WHERE state='BAD'
    ON CONFLICT(organization_id,kind,subject_key) WHERE closed_at IS NULL DO UPDATE
    SET last_valid_at=greatest(operational_incidents.last_valid_at,excluded.last_valid_at),
        vehicle_id=excluded.vehicle_id,vehicle_name=excluded.vehicle_name,trip_id=excluded.trip_id
    WHERE (operational_incidents.last_valid_at,operational_incidents.vehicle_id,
           operational_incidents.vehicle_name,operational_incidents.trip_id)
          IS DISTINCT FROM
          (greatest(operational_incidents.last_valid_at,excluded.last_valid_at),excluded.vehicle_id,
           excluded.vehicle_name,excluded.trip_id);
END;
$$;

CREATE OR REPLACE FUNCTION reconcile_reconstruction_anchor(target_device text, anchor timestamptz, is_fix boolean)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE
    before_at timestamptz;
    after_at timestamptz;
    edge record;
    profile text;
    explicit_loss boolean;
    restored boolean;
    synced boolean;
    waiting boolean := false;
BEGIN
    SELECT p.recorded_at INTO before_at FROM gps_positions p
    WHERE p.device_id=target_device AND p.recorded_at<anchor ORDER BY p.recorded_at DESC LIMIT 1;

    IF is_fix THEN
        SELECT p.recorded_at INTO after_at FROM gps_positions p
        WHERE p.device_id=target_device AND p.recorded_at>anchor ORDER BY p.recorded_at LIMIT 1;

        IF NOT EXISTS (SELECT 1 FROM gps_positions p WHERE p.device_id=target_device AND p.recorded_at=anchor) THEN
            RETURN false;
        END IF;

        UPDATE reconstruction_attempts a SET status='SUPERSEDED',active=false
        WHERE a.device_id=target_device AND a.active AND a.start_at<anchor AND a.end_at>anchor
          AND tstzrange(least(a.start_at,a.end_at),greatest(a.start_at,a.end_at),'()') @> anchor;
    ELSE
        SELECT p.recorded_at INTO after_at FROM gps_positions p
        WHERE p.device_id=target_device AND p.recorded_at>=anchor ORDER BY p.recorded_at LIMIT 1;
    END IF;

    SELECT coalesce((SELECT h.synced FROM device_heartbeat h WHERE h.device_id=target_device),false) INTO synced;
    FOR edge IN
        SELECT * FROM (VALUES
            (before_at, CASE WHEN is_fix THEN anchor ELSE after_at END),
            (CASE WHEN is_fix THEN anchor END,after_at)
        ) AS edges(left_at,right_at)
        WHERE left_at IS NOT NULL AND right_at>left_at
    LOOP
        SELECT EXISTS (
            SELECT 1 FROM signal_events loss WHERE loss.device_id=target_device AND loss.gps_status='LOST'
            AND loss.recorded_at>edge.left_at AND loss.recorded_at<edge.right_at
        ) INTO explicit_loss;
        IF NOT explicit_loss AND edge.right_at-edge.left_at<=interval '30 seconds' THEN CONTINUE; END IF;

        profile := NULL;
        IF edge.right_at-edge.left_at<=interval '15 minutes' THEN
            SELECT t.vehicle_profile INTO profile
            FROM trips t JOIN devices d ON d.id=target_device AND d.organization_id=t.organization_id
            WHERE t.gps_device_id=d.id AND t.started_at<=edge.left_at
              AND (coalesce(t.arrived_at,t.interrupted_at) IS NULL OR coalesce(t.arrived_at,t.interrupted_at)>=edge.right_at)
              AND t.vehicle_profile IS NOT NULL
            ORDER BY t.started_at DESC,t.id LIMIT 1;
        END IF;

        IF profile IS NULL THEN
            IF NOT explicit_loss THEN CONTINUE; END IF;
            -- Use the first loss carried by this adjacent pair, and require a subsequent
            -- VALID before (or at) the restoring GPS fix.
            SELECT EXISTS (
                SELECT 1 FROM signal_events valid
                WHERE valid.device_id=target_device AND valid.gps_status='VALID'
                  AND valid.recorded_at<=edge.right_at
                  AND valid.recorded_at>(
                    SELECT min(loss.recorded_at) FROM signal_events loss
                    WHERE loss.device_id=target_device AND loss.gps_status='LOST'
                      AND loss.recorded_at>edge.left_at AND loss.recorded_at<edge.right_at)
            ) INTO restored;
            IF NOT restored THEN CONTINUE; END IF;
            IF NOT synced THEN waiting := true; CONTINUE; END IF;
        END IF;

        -- Multiple backend replicas or a late concurrent fix can race this insert.
        -- The unique active key prevents duplicates; the fix's own queue entry
        -- supersedes any crossed estimate without dropping the archived result.
        INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status,road_profile)
        VALUES (target_device,edge.left_at,edge.right_at,'PENDING',profile)
        ON CONFLICT (device_id,start_at,end_at) WHERE active DO UPDATE
            SET road_profile=excluded.road_profile,status='PENDING',result=NULL,created_at=now()
            WHERE reconstruction_attempts.road_profile IS NULL AND excluded.road_profile IS NOT NULL;
    END LOOP;
    RETURN waiting;
END $$;

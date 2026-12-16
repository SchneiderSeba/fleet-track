CREATE TABLE operational_alert_rules (
    organization_id text PRIMARY KEY REFERENCES organizations(id),
    offline_seconds integer NOT NULL CHECK (offline_seconds BETWEEN 15 AND 600),
    gps_loss_seconds integer NOT NULL CHECK (gps_loss_seconds BETWEEN 5 AND 600),
    deviation_meters integer NOT NULL CHECK (deviation_meters BETWEEN 25 AND 2000),
    deviation_seconds integer NOT NULL CHECK (deviation_seconds BETWEEN 10 AND 300)
);

CREATE TABLE operational_incidents (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id text NOT NULL REFERENCES organizations(id),
    kind text NOT NULL CHECK (kind IN ('OFFLINE','GPS_LOST','OFF_ROUTE')),
    subject_key text NOT NULL,
    device_id text NOT NULL,
    vehicle_id text NOT NULL,
    vehicle_name text NOT NULL,
    trip_id uuid,
    opened_at timestamptz NOT NULL,
    last_valid_at timestamptz,
    acknowledged_at timestamptz,
    acknowledged_by text,
    closed_at timestamptz,
    closed_reason text CHECK (closed_reason IN ('RECOVERED','MONITORING_ENDED')),
    CHECK ((acknowledged_at IS NULL) = (acknowledged_by IS NULL)),
    CHECK ((closed_at IS NULL) = (closed_reason IS NULL))
);
-- Historical snapshots intentionally do not reference live assets so that closing
-- or deleting a simulated device cannot erase or block the incident history.
CREATE UNIQUE INDEX one_open_operational_incident
    ON operational_incidents(organization_id,kind,subject_key) WHERE closed_at IS NULL;
CREATE INDEX operational_incidents_history ON operational_incidents(organization_id,opened_at DESC,id DESC);

CREATE FUNCTION evaluate_operational_incidents(at_time timestamptz) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    -- A single short reconciliation may run at a time, including across replicas.
    IF NOT pg_try_advisory_xact_lock(60416,16) THEN RETURN; END IF;
    WITH active_trip AS MATERIALIZED (
        SELECT DISTINCT ON (organization_id,gps_device_id)
            id,organization_id,gps_device_id,vehicle_id,started_at,planned_route
        FROM trips WHERE started_at IS NOT NULL AND arrived_at IS NULL AND cancelled_at IS NULL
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

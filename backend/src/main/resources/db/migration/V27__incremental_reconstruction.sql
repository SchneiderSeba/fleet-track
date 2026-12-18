-- A committed fix or signal makes its local neighborhood dirty. No acknowledgement
-- can leave the position committed without its reconstruction work.
CREATE TABLE reconstruction_work (
    device_id text NOT NULL REFERENCES devices ON DELETE CASCADE,
    anchor_at timestamptz NOT NULL,
    is_fix boolean NOT NULL,
    queued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (device_id, anchor_at, is_fix)
);
CREATE INDEX reconstruction_work_order ON reconstruction_work(queued_at, device_id, anchor_at, is_fix);

CREATE TABLE reconstruction_sync_work (
    device_id text NOT NULL REFERENCES devices ON DELETE CASCADE,
    anchor_at timestamptz NOT NULL,
    is_fix boolean NOT NULL,
    queued_at timestamptz NOT NULL,
    PRIMARY KEY (device_id, anchor_at, is_fix)
);

CREATE TABLE reconstruction_backfill (
    device_id text PRIMARY KEY REFERENCES devices ON DELETE CASCADE,
    after_at timestamptz NOT NULL DEFAULT '-infinity',
    through_at timestamptz NOT NULL,
    touched_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX reconstruction_backfill_order ON reconstruction_backfill(touched_at, device_id);

CREATE INDEX reconstruction_pending_dispatch ON reconstruction_attempts(id)
    WHERE active AND status='PENDING';
CREATE INDEX reconstruction_active_window ON reconstruction_attempts USING gist
    (tstzrange(least(start_at,end_at),greatest(start_at,end_at),'()')) WHERE active;
CREATE INDEX reconstruction_profile_lookup ON trips(gps_device_id,started_at DESC)
    WHERE vehicle_profile IS NOT NULL AND started_at IS NOT NULL;

CREATE FUNCTION enqueue_reconstruction_work() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO reconstruction_work(device_id,anchor_at,is_fix)
    VALUES (NEW.device_id,NEW.recorded_at,TG_TABLE_NAME='gps_positions')
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END $$;
CREATE TRIGGER reconstruction_fix_insert AFTER INSERT ON gps_positions
    FOR EACH ROW EXECUTE FUNCTION enqueue_reconstruction_work();
CREATE TRIGGER reconstruction_signal_insert AFTER INSERT ON signal_events
    FOR EACH ROW EXECUTE FUNCTION enqueue_reconstruction_work();

-- Snapshot only a high-water mark per device; the scheduler walks actual fixes later.
INSERT INTO reconstruction_backfill(device_id,through_at)
SELECT d.id,p.recorded_at FROM devices d CROSS JOIN LATERAL (
    SELECT recorded_at FROM gps_positions WHERE device_id=d.id ORDER BY recorded_at DESC LIMIT 1
) p;

-- Returns true only when the legacy unprofiled estimate needs a synced phone.
-- A real fix invalidates a crossing estimate, but keeps its original geometry
-- in the history. Only immediate neighboring fixes can form replacement gaps.
CREATE FUNCTION reconcile_reconstruction_anchor(target_device text, anchor timestamptz, is_fix boolean)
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
              AND (t.arrived_at IS NULL OR t.arrived_at>=edge.right_at)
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

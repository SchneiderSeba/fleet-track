CREATE INDEX trips_admin_page ON trips(organization_id,planned_start DESC,id DESC);
CREATE INDEX trips_driver_page ON trips(organization_id,driver_user_id,planned_start DESC,id DESC);
CREATE INDEX trips_active_dispatch ON trips(organization_id,planned_start DESC,id DESC)
    WHERE started_at IS NOT NULL AND arrived_at IS NULL AND cancelled_at IS NULL;
CREATE INDEX trips_closed_gps_window ON trips(gps_device_id,arrived_at,started_at)
    WHERE arrived_at IS NOT NULL AND gps_device_id IS NOT NULL;

CREATE TABLE trip_history_revision (
    trip_id uuid PRIMARY KEY REFERENCES trips ON DELETE CASCADE,
    version bigint NOT NULL CHECK (version>0)
);

-- Keep a per-trip revision separate from the trip row. Active routes still
-- refresh; normally new telemetry does not update any revision rows.
CREATE FUNCTION bump_closed_history_for_fix() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.gps_device_id=NEW.device_id
      AND t.arrived_at>=NEW.recorded_at AND t.started_at<=NEW.recorded_at
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    RETURN NEW;
END $$;
CREATE TRIGGER closed_history_fix AFTER INSERT ON gps_positions
    FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_fix();
CREATE TRIGGER closed_history_signal AFTER INSERT ON signal_events
    FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_fix();

CREATE FUNCTION bump_closed_history_for_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' AND ROW(NEW.status,NEW.active,NEW.result,NEW.road_profile)
        IS NOT DISTINCT FROM ROW(OLD.status,OLD.active,OLD.result,OLD.road_profile) THEN RETURN NEW; END IF;
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.gps_device_id=NEW.device_id
      AND t.arrived_at>=NEW.end_at AND t.started_at<=NEW.start_at
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    RETURN NEW;
END $$;
CREATE TRIGGER closed_history_attempt AFTER INSERT OR UPDATE OF status,active,result,road_profile
    ON reconstruction_attempts FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_attempt();

CREATE FUNCTION bump_closed_history_for_trip_details() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    trip uuid := CASE WHEN TG_OP='DELETE' THEN OLD.trip_id ELSE NEW.trip_id END;
    organization text;
BEGIN
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t WHERE t.id=trip AND t.arrived_at IS NOT NULL
    ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    IF FOUND AND TG_TABLE_NAME='trip_efficiency_inputs' THEN
        SELECT organization_id INTO organization FROM trips WHERE id=trip;
        PERFORM mark_fleet_change(organization,'history');
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER closed_history_stops AFTER INSERT OR UPDATE OR DELETE ON trip_stops
    FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_trip_details();
CREATE TRIGGER closed_history_costs AFTER INSERT OR UPDATE OR DELETE ON trip_efficiency_inputs
    FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_trip_details();

CREATE FUNCTION bump_closed_history_for_work() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    organization text := CASE WHEN TG_OP='DELETE' THEN OLD.organization_id ELSE NEW.organization_id END;
    employee bigint := CASE WHEN TG_OP='DELETE' THEN OLD.user_id ELSE NEW.user_id END;
BEGIN
    IF TG_OP='UPDATE' AND ROW(NEW.started_at,NEW.ended_at)
        IS NOT DISTINCT FROM ROW(OLD.started_at,OLD.ended_at) THEN RETURN NULL; END IF;
    INSERT INTO trip_history_revision(trip_id,version)
    SELECT t.id,1 FROM trips t
    WHERE t.organization_id=organization AND t.driver_user_id=employee AND t.arrived_at IS NOT NULL
      AND ((TG_OP<>'INSERT' AND OLD.started_at<t.arrived_at AND coalesce(OLD.ended_at,'infinity')>t.started_at)
        OR (TG_OP<>'DELETE' AND NEW.started_at<t.arrived_at AND coalesce(NEW.ended_at,'infinity')>t.started_at))
    ORDER BY t.id ON CONFLICT (trip_id) DO UPDATE SET version=trip_history_revision.version+1;
    IF FOUND THEN PERFORM mark_fleet_change(organization,'history'); END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER closed_history_work AFTER INSERT OR UPDATE OF started_at,ended_at OR DELETE ON work_shifts
    FOR EACH ROW EXECUTE FUNCTION bump_closed_history_for_work();

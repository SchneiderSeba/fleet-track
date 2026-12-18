-- A durable revision per organization/topic/device makes commit order irrelevant
-- across backend replicas. Never expire live counters: clients compare equality.
CREATE TABLE fleet_change_revisions (
    organization_id text REFERENCES organizations ON DELETE CASCADE,
    topic text CHECK (topic IN ('vehicles','analytics','trips','history')),
    subject text,
    revision bigint NOT NULL DEFAULT 1,
    PRIMARY KEY (organization_id,topic,subject)
);

CREATE FUNCTION mark_fleet_change(org text, topic_name text, subject_id text DEFAULT '') RETURNS void
LANGUAGE sql AS $$
    INSERT INTO fleet_change_revisions(organization_id,topic,subject) SELECT org,topic_name,subject_id
    WHERE org IS NOT NULL
    ON CONFLICT (organization_id,topic,subject) DO UPDATE
    SET revision=fleet_change_revisions.revision+1;
$$;

CREATE FUNCTION notify_fleet_device_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    device text := CASE WHEN TG_OP='DELETE' THEN OLD.device_id ELSE NEW.device_id END;
    org text;
BEGIN
    SELECT organization_id INTO org FROM devices WHERE id=device;
    IF TG_TABLE_NAME <> 'device_heartbeat' THEN
        PERFORM mark_fleet_change(org,'history',device);
    END IF;
    IF TG_TABLE_NAME='reconstruction_attempts' THEN
        PERFORM mark_fleet_change(org,'analytics',device);
    ELSE
        PERFORM mark_fleet_change(org,'vehicles',device);
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER fleet_change_fix AFTER INSERT OR UPDATE OR DELETE ON gps_positions
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_device_change();
CREATE TRIGGER fleet_change_signal AFTER INSERT OR UPDATE OR DELETE ON signal_events
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_device_change();
CREATE TRIGGER fleet_change_heartbeat AFTER INSERT OR UPDATE OR DELETE ON device_heartbeat
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_device_change();
CREATE TRIGGER fleet_change_reconstruction AFTER INSERT OR UPDATE OR DELETE ON reconstruction_attempts
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_device_change();

CREATE FUNCTION notify_fleet_entity_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    org text := CASE WHEN TG_OP='DELETE' THEN OLD.organization_id ELSE NEW.organization_id END;
BEGIN
    IF TG_TABLE_NAME='trips' THEN
        PERFORM mark_fleet_change(org,'trips');
    ELSE
        PERFORM mark_fleet_change(org,'vehicles');
    END IF;
    IF TG_TABLE_NAME IN ('trips','devices','vehicles','phone_vehicle_links') THEN
        PERFORM mark_fleet_change(org,'history');
    END IF;
    IF TG_TABLE_NAME='devices' AND TG_OP='DELETE' THEN
        -- Increment coarse revisions before pruning per-device state.
        PERFORM mark_fleet_change(org,'analytics');
        DELETE FROM fleet_change_revisions r WHERE r.organization_id=org AND r.subject=OLD.id;
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER fleet_change_vehicles AFTER INSERT OR UPDATE OR DELETE ON vehicles
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_entity_change();
CREATE TRIGGER fleet_change_fleets AFTER INSERT OR UPDATE OR DELETE ON fleets
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_entity_change();
CREATE TRIGGER fleet_change_devices AFTER INSERT OR UPDATE OR DELETE ON devices
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_entity_change();
CREATE TRIGGER fleet_change_links AFTER INSERT OR UPDATE OR DELETE ON phone_vehicle_links
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_entity_change();
CREATE TRIGGER fleet_change_trips AFTER INSERT OR UPDATE OR DELETE ON trips
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_entity_change();

CREATE FUNCTION notify_fleet_stop_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    trip uuid := CASE WHEN TG_OP='DELETE' THEN OLD.trip_id ELSE NEW.trip_id END;
    org text;
BEGIN
    SELECT organization_id INTO org FROM trips WHERE id=trip;
    PERFORM mark_fleet_change(org,'trips');
    PERFORM mark_fleet_change(org,'history');
    RETURN NULL;
END $$;
CREATE TRIGGER fleet_change_stops AFTER INSERT OR UPDATE OR DELETE ON trip_stops
    FOR EACH ROW EXECUTE FUNCTION notify_fleet_stop_change();

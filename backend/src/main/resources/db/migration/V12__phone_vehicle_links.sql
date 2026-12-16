-- Keep the physical/standalone association as the fallback; link real vehicles
-- in capture-time intervals so old or late GPS points never move with the phone.
CREATE TABLE phone_vehicle_links (
  device_id text NOT NULL REFERENCES devices(id),
  organization_id text NOT NULL,
  vehicle_id text NOT NULL,
  driver_user_id bigint NOT NULL,
  linked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  unlinked_at timestamptz,
  PRIMARY KEY (device_id, linked_at),
  FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id),
  CHECK (unlinked_at IS NULL OR unlinked_at >= linked_at)
);
CREATE UNIQUE INDEX phone_vehicle_current_device ON phone_vehicle_links(device_id) WHERE unlinked_at IS NULL;
CREATE UNIQUE INDEX phone_vehicle_current_vehicle ON phone_vehicle_links(organization_id,vehicle_id) WHERE unlinked_at IS NULL;
CREATE INDEX phone_vehicle_history ON phone_vehicle_links(organization_id,vehicle_id,linked_at);

CREATE FUNCTION fleet_device_label(device_id text) RETURNS text
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
  SELECT CASE WHEN device_id ~ '^phone-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
         THEN 'Driver phone ' || upper(right(device_id,4)) ELSE device_id END
$$;

CREATE VIEW vehicle_device_periods AS
  SELECT organization_id,vehicle_id,device_id,tstzrange(linked_at,unlinked_at) AS period
  FROM phone_vehicle_links
  UNION ALL
  SELECT d.organization_id,d.vehicle_id,d.id,remaining.period
  FROM devices d
  CROSS JOIN LATERAL unnest(
    tstzmultirange(tstzrange(NULL,NULL)) -
      coalesce((SELECT range_agg(tstzrange(l.linked_at,l.unlinked_at)) FROM phone_vehicle_links l
                WHERE l.device_id=d.id), '{}'::tstzmultirange)
  ) AS remaining(period);

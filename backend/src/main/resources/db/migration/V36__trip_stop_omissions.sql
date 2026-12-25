-- Append a separate explanation for a historical trip closed before stop outcomes were recorded.
-- Existing driver evidence and original arrival/stop timestamps remain untouched.
ALTER TABLE trips ADD CONSTRAINT trips_org_id UNIQUE (organization_id,id);
CREATE TABLE trip_stop_omissions (
 organization_id text NOT NULL,
 trip_id uuid NOT NULL,
 ordinal integer NOT NULL,
 actor_id bigint NOT NULL,
 recorded_at timestamptz NOT NULL DEFAULT now(),
 reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
 PRIMARY KEY (trip_id,ordinal),
 FOREIGN KEY (trip_id,ordinal) REFERENCES trip_stops(trip_id,ordinal),
 FOREIGN KEY (organization_id,trip_id) REFERENCES trips(organization_id,id),
 FOREIGN KEY (organization_id,actor_id) REFERENCES users(organization_id,id)
);

CREATE TABLE work_shifts (
 id uuid PRIMARY KEY, organization_id text NOT NULL, user_id bigint NOT NULL,
 started_at timestamptz NOT NULL DEFAULT now(), ended_at timestamptz,
 FOREIGN KEY (organization_id,user_id) REFERENCES users(organization_id,id),
 CHECK (ended_at IS NULL OR ended_at >= started_at)
);
CREATE UNIQUE INDEX one_open_shift ON work_shifts(user_id) WHERE ended_at IS NULL;
CREATE TABLE work_pulses (
 shift_id uuid NOT NULL REFERENCES work_shifts(id), recorded_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(shift_id,recorded_at)
);
CREATE TABLE work_corrections (
 id bigserial PRIMARY KEY, shift_id uuid NOT NULL REFERENCES work_shifts(id),
 actor_id bigint NOT NULL REFERENCES users(id), reason text NOT NULL,
 old_start timestamptz NOT NULL, old_end timestamptz, new_start timestamptz NOT NULL,
 new_end timestamptz NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);

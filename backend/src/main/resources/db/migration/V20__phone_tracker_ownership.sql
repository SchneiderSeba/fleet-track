ALTER TABLE devices ADD UNIQUE (organization_id,id);

CREATE TABLE phone_trackers (
    device_id text PRIMARY KEY,
    organization_id text NOT NULL,
    owner_user_id bigint,
    browser_id uuid,
    enrolled_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_at timestamptz,
    revoked_by bigint,
    FOREIGN KEY (organization_id,device_id) REFERENCES devices(organization_id,id),
    UNIQUE (organization_id,owner_user_id,browser_id),
    CHECK ((owner_user_id IS NOT NULL AND browser_id IS NOT NULL)
        OR (owner_user_id IS NULL AND browser_id IS NULL AND revoked_at IS NOT NULL)),
    CHECK ((revoked_at IS NULL) = (revoked_by IS NULL))
);
-- Keep historical owner/actor IDs even if a user is later removed.
-- Existing devices and vehicle periods are deliberately not rewritten or guessed.

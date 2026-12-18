-- No FK to users: deleting the account must not re-enable bootstrap.
CREATE TABLE fleet_admin_bootstrap (
    organization_id text PRIMARY KEY REFERENCES organizations(id),
    completed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

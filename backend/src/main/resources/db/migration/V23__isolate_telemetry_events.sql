ALTER TABLE telemetry_inbox
    ADD COLUMN normalized_payload jsonb,
    ADD COLUMN attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN last_attempt_at timestamptz,
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN rejected_at timestamptz,
    ADD COLUMN failure_reason text,
    ADD CHECK (rejected_at IS NULL OR (processed_at IS NULL AND failure_reason IS NOT NULL));

DROP INDEX telemetry_pending;
CREATE INDEX telemetry_pending ON telemetry_inbox (next_attempt_at, delivered_at, device_id, event_id)
    WHERE processed_at IS NULL AND rejected_at IS NULL;
CREATE INDEX telemetry_failures ON telemetry_inbox (device_id, delivered_at DESC)
    WHERE failure_reason IS NOT NULL;

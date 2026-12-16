-- Replay reads current and replaced attempts, not just the active unique index.
CREATE INDEX reconstruction_attempts_replay_window ON reconstruction_attempts(device_id, start_at, end_at);

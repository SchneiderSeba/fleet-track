-- Existing rows have no source flag; avoid rewriting the position history.
ALTER TABLE gps_positions ADD COLUMN speed_measured boolean;

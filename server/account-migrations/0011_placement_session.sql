-- Bind page_placements to the cloud session that wrote them.
-- Additive. Does not bump sync schema_version.
-- position uses the same byte order as every other position column.

ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS cloud_session bigint;

ALTER TABLE page_placements
  ADD COLUMN IF NOT EXISTS session bigint;

ALTER TABLE page_placements
  ALTER COLUMN position TYPE text COLLATE "C";

CREATE INDEX IF NOT EXISTS page_placements_session
  ON page_placements (user_id, session);

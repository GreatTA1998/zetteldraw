-- Bring an already-applied 0010/0011 database to the amended schema.
-- Additive. Does not bump sync schema_version.

ALTER TABLE log_pages
  ALTER COLUMN page_ids TYPE text[] USING page_ids::text[];

CREATE INDEX IF NOT EXISTS log_pages_ids ON log_pages USING gin (page_ids);

ALTER TABLE page_placements
  ADD COLUMN IF NOT EXISTS epoch bigint;

UPDATE page_placements p
   SET epoch = w.claimed_at
  FROM live_writers w
 WHERE p.user_id = w.user_id
   AND p.epoch IS NULL;

UPDATE page_placements SET epoch = 0 WHERE epoch IS NULL;

ALTER TABLE page_placements ALTER COLUMN epoch SET NOT NULL;

ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS converged_rev bigint;

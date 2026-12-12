-- Page structure while the cloud holds the lease. Additive only.
-- Does not bump sync schema_version.

CREATE TABLE IF NOT EXISTS log_pages (
  ink_hash   text   PRIMARY KEY,
  page_ids   text[] NOT NULL,
  created_at bigint NOT NULL
);
CREATE INDEX IF NOT EXISTS log_pages_ids ON log_pages USING gin (page_ids);

CREATE TABLE IF NOT EXISTS page_placements (
  user_id    text   NOT NULL,
  page_id    uuid   NOT NULL,
  epoch      bigint NOT NULL,
  home_log   uuid   NOT NULL,
  home_hash  text   NOT NULL,
  log_id     uuid   NOT NULL,
  log_hash   text   NOT NULL,
  position   text   COLLATE "C" NOT NULL,
  deleted_at bigint,
  rev        bigint NOT NULL,
  PRIMARY KEY (user_id, page_id)
);
CREATE INDEX IF NOT EXISTS page_placements_log  ON page_placements (user_id, log_id);
CREATE INDEX IF NOT EXISTS page_placements_home ON page_placements (user_id, home_log);

ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS converged_rev bigint;

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE log_pages ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE log_pages FROM anon, authenticated';
    EXECUTE 'ALTER TABLE page_placements ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE page_placements FROM anon, authenticated';
  END IF;
END $$;

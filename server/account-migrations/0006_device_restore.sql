-- Per-device restore completion, set by the client after it verifies local counts.
-- Server-only; does not bump sync schema_version.

CREATE TABLE IF NOT EXISTS device_restores (
    user_id               text NOT NULL,
    device_id             text NOT NULL,
    restore_completed_at  bigint NOT NULL,
    notebooks             integer NOT NULL,
    pages                 integer NOT NULL,
    PRIMARY KEY (user_id, device_id)
);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE device_restores ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE device_restores FROM anon, authenticated';
  END IF;
END $$;

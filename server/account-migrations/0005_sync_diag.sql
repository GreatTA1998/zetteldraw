-- Client restore/sync diagnostics (POST /sync/diag). Server-only; does not bump sync schema_version.
-- Never stores ink bytes or auth tokens.

CREATE TABLE IF NOT EXISTS sync_diag (
    id           bigserial PRIMARY KEY,
    created_at   timestamptz NOT NULL DEFAULT now(),
    user_id      text NOT NULL,
    device_id    text NOT NULL DEFAULT '',
    app_version  integer,
    launch_id    integer,
    phase        text NOT NULL,
    last_error   jsonb,
    counts       jsonb,
    bytes        bigint,
    elapsed_ms   integer,
    door         text NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS sync_diag_user_created ON sync_diag (user_id, created_at DESC);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE sync_diag ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE sync_diag FROM anon, authenticated';
  END IF;
END $$;

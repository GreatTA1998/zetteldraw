-- Cloud-live writer. Does not bump sync schema_version.
-- writer_kind is the named lease role: device | cloud.

ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS writer_kind text NOT NULL DEFAULT 'device',
  ADD COLUMN IF NOT EXISTS cloud_edit_count integer NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS cloud_undo_log uuid,
  ADD COLUMN IF NOT EXISTS cloud_undo_prev text,
  ADD COLUMN IF NOT EXISTS cloud_undo_after text,
  ADD COLUMN IF NOT EXISTS cloud_undo_page uuid;

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'live_writers_writer_kind_chk'
  ) THEN
    ALTER TABLE live_writers
      ADD CONSTRAINT live_writers_writer_kind_chk CHECK (writer_kind IN ('device', 'cloud'));
  END IF;
END $$;

CREATE TABLE IF NOT EXISTS structure_ops (
    id         uuid PRIMARY KEY,
    user_id    text NOT NULL,
    kind       text NOT NULL,
    page_id    uuid NOT NULL,
    payload    jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at bigint NOT NULL
);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE structure_ops ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE structure_ops FROM anon, authenticated';
  END IF;
END $$;

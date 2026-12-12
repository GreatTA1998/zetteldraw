-- Cloud-live writer + page structure overlay. Does not bump sync schema_version.
-- writer_kind is the named lease role: device | cloud. Missing/old rows are device.

ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS writer_kind text NOT NULL DEFAULT 'device',
  ADD COLUMN IF NOT EXISTS cloud_edit_count integer NOT NULL DEFAULT 0;

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'live_writers_writer_kind_chk'
  ) THEN
    ALTER TABLE live_writers
      ADD CONSTRAINT live_writers_writer_kind_chk CHECK (writer_kind IN ('device', 'cloud'));
  END IF;
END $$;

CREATE TABLE IF NOT EXISTS page_placements (
    user_id      text NOT NULL,
    page_id      uuid NOT NULL,
    notebook_id  uuid,
    position     text COLLATE "C" NOT NULL,
    deleted_at   bigint,
    updated_at   bigint NOT NULL,
    PRIMARY KEY (user_id, page_id)
);

CREATE INDEX IF NOT EXISTS page_placements_nb
  ON page_placements (user_id, notebook_id, position, page_id);

CREATE TABLE IF NOT EXISTS structure_ops (
    id         uuid PRIMARY KEY,
    user_id    text NOT NULL,
    kind       text NOT NULL,
    page_id    uuid NOT NULL,
    payload    jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS structure_ops_user ON structure_ops (user_id, created_at);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE page_placements ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE page_placements FROM anon, authenticated';
    EXECUTE 'ALTER TABLE structure_ops ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE structure_ops FROM anon, authenticated';
  END IF;
END $$;

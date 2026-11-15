-- Notes + launch logs from Boox Settings (POST /sync/device-log).
-- Server-only; does not bump sync schema_version.

CREATE TABLE IF NOT EXISTS device_messages (
    id           bigserial PRIMARY KEY,
    user_id      text NOT NULL REFERENCES users (id),
    device_id    text NOT NULL,
    kind         text NOT NULL DEFAULT 'note',
    app_version  integer,
    body         text NOT NULL,
    created_at   bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS device_messages_user_created
    ON device_messages (user_id, created_at DESC);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE device_messages ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE device_messages FROM anon, authenticated';
  END IF;
END $$;

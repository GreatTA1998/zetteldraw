-- Explicit 5-state lease machine + append-only log version recovery log.
-- Strictly additive: legacy columns (writer_kind, transfer_prepared_at,
-- lost_device_ack_at, handoff_until) stay populated for zero-downtime rollback.
-- Does not bump sync schema_version.

ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS lease_state    text   NOT NULL DEFAULT 'device_live',
  ADD COLUMN IF NOT EXISTS prepare_reason text,
  ADD COLUMN IF NOT EXISTS prepared_rev   bigint,
  ADD COLUMN IF NOT EXISTS handoff_rev    bigint,
  ADD COLUMN IF NOT EXISTS return_state   text;

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'live_writers_lease_state_chk'
  ) THEN
    ALTER TABLE live_writers
      ADD CONSTRAINT live_writers_lease_state_chk
      CHECK (lease_state IN ('device_live', 'device_prepared', 'cloud_live', 'handoff_open'));
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'live_writers_prepare_reason_chk'
  ) THEN
    ALTER TABLE live_writers
      ADD CONSTRAINT live_writers_prepare_reason_chk
      CHECK (prepare_reason IS NULL OR prepare_reason IN ('prepared', 'lost_device'));
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'live_writers_return_state_chk'
  ) THEN
    ALTER TABLE live_writers
      ADD CONSTRAINT live_writers_return_state_chk
      CHECK (return_state IS NULL OR return_state IN ('device_live', 'cloud_live'));
  END IF;
END $$;

-- Backfill existing rows from legacy columns into explicit lease_state.
WITH current_max AS (
  SELECT GREATEST(
    COALESCE((SELECT max(rev) FROM notebooks), 0),
    COALESCE((SELECT max(rev) FROM notebook_logs), 0),
    COALESCE((SELECT max(rev) FROM page_links), 0)
  )::bigint AS rev
)
UPDATE live_writers lw
SET
  lease_state = CASE
    WHEN lw.handoff_until IS NOT NULL
      AND lw.handoff_until > (EXTRACT(EPOCH FROM now()) * 1000)::bigint
      THEN 'handoff_open'
    WHEN lw.writer_kind = 'cloud'
      THEN 'cloud_live'
    WHEN lw.transfer_prepared_at IS NOT NULL OR lw.lost_device_ack_at IS NOT NULL
      THEN 'device_prepared'
    ELSE 'device_live'
  END,
  prepare_reason = CASE
    WHEN lw.writer_kind = 'device'
      AND (lw.handoff_until IS NULL OR lw.handoff_until <= (EXTRACT(EPOCH FROM now()) * 1000)::bigint)
      AND lw.transfer_prepared_at IS NOT NULL
      THEN 'prepared'
    WHEN lw.writer_kind = 'device'
      AND (lw.handoff_until IS NULL OR lw.handoff_until <= (EXTRACT(EPOCH FROM now()) * 1000)::bigint)
      AND lw.lost_device_ack_at IS NOT NULL
      THEN 'lost_device'
    ELSE NULL
  END,
  prepared_rev = CASE
    WHEN lw.writer_kind = 'device'
      AND (lw.handoff_until IS NULL OR lw.handoff_until <= (EXTRACT(EPOCH FROM now()) * 1000)::bigint)
      AND (lw.transfer_prepared_at IS NOT NULL OR lw.lost_device_ack_at IS NOT NULL)
      THEN (SELECT rev FROM current_max)
    ELSE NULL
  END,
  handoff_rev = CASE
    WHEN lw.handoff_until IS NOT NULL
      AND lw.handoff_until > (EXTRACT(EPOCH FROM now()) * 1000)::bigint
      THEN (SELECT rev FROM current_max)
    ELSE NULL
  END,
  return_state = CASE
    WHEN lw.handoff_until IS NOT NULL
      AND lw.handoff_until > (EXTRACT(EPOCH FROM now()) * 1000)::bigint
      THEN CASE WHEN lw.writer_kind = 'cloud' THEN 'cloud_live' ELSE 'device_live' END
    ELSE NULL
  END
WHERE lw.lease_state = 'device_live'
  AND lw.prepare_reason IS NULL
  AND lw.prepared_rev IS NULL
  AND lw.handoff_rev IS NULL
  AND lw.return_state IS NULL;

-- Append-only recovery audit log for every replaced notebook_logs.ink_hash (I-5).
CREATE TABLE IF NOT EXISTS notebook_log_versions (
    id               uuid PRIMARY KEY,
    log_id           uuid NOT NULL,
    user_id          text NOT NULL,
    ink_hash         text NOT NULL,
    ink_bytes        bigint NOT NULL,
    replaced_by_hash text,
    source           text NOT NULL,
    rev              bigint NOT NULL,
    created_at       bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS notebook_log_versions_log_rev
    ON notebook_log_versions (log_id, rev DESC);

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE notebook_log_versions ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE notebook_log_versions FROM anon, authenticated';
  END IF;
END $$;

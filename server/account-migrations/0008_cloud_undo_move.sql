-- Undo for a page move restores the destination log as well as the source.
ALTER TABLE live_writers
  ADD COLUMN IF NOT EXISTS cloud_undo_dest_log uuid,
  ADD COLUMN IF NOT EXISTS cloud_undo_dest_prev text,
  ADD COLUMN IF NOT EXISTS cloud_undo_dest_after text,
  ADD COLUMN IF NOT EXISTS cloud_undo_nb_parent uuid,
  ADD COLUMN IF NOT EXISTS cloud_undo_nb_position text,
  ADD COLUMN IF NOT EXISTS cloud_undo_nb_after_parent uuid,
  ADD COLUMN IF NOT EXISTS cloud_undo_nb_after_position text;

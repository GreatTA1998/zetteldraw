-- The browser engine that holds a cloud_live lease. Not a lease state: cloud_live
-- pushes and claims are accepted only from this device id.

ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_device_id text;

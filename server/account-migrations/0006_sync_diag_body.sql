-- Launch log / crash text on sync_diag (POST /sync/diag body field).

ALTER TABLE sync_diag ADD COLUMN IF NOT EXISTS body text;

-- Per-worker credential (CWDI-182): SHA-256 of the worker's secret, hex. Null means no secret yet, or reset by an
-- admin; the next registration then issues a new one.
ALTER TABLE tray_worker ADD COLUMN secret_hash VARCHAR(64);
-- The secret an admin reset, so the old secret can't simply be presented again as a "worker-chosen" one.
ALTER TABLE tray_worker ADD COLUMN revoked_secret_hash VARCHAR(64);

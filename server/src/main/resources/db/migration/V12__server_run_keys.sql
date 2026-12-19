-- Keys and approval for runs of the Pentaho Server. Portable SQL: runs on PostgreSQL and H2.
-- The worker's two public keys (JWK, "enc" and "sig"), as JSON, and their fingerprint.
ALTER TABLE tray_worker ADD COLUMN run_keys TEXT;
ALTER TABLE tray_worker ADD COLUMN run_keys_fingerprint VARCHAR(64);
-- An administrator's approval of server runs, as JSON: {"fingerprint","advertisedUrl","labels","by","at"}.
-- It holds only while the worker has exactly these keys, this address and these labels.
ALTER TABLE tray_worker ADD COLUMN server_runs_approval TEXT;

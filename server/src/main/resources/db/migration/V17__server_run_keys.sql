-- Keys and approval for runs of the Pentaho Server. Portable SQL: runs on PostgreSQL and H2.
-- The worker's two public keys (JWK, "enc" and "sig"), as JSON, and their fingerprint.
ALTER TABLE tray_worker ADD COLUMN run_keys TEXT;
ALTER TABLE tray_worker ADD COLUMN run_keys_fingerprint VARCHAR(64);
-- An administrator's approval of server runs, as JSON: {"fingerprint","advertisedUrl","labels","by","at"}.
-- It holds only while the worker has exactly these keys, this address and these labels.
ALTER TABLE tray_worker ADD COLUMN server_runs_approval TEXT;

-- A job whose pipeline comes from the Pentaho Server (source_type 'server'). The server chose its run id.
ALTER TABLE tray_job ADD COLUMN run_id VARCHAR(36);
ALTER TABLE tray_job ADD COLUMN source_kettle VARCHAR(16);
ALTER TABLE tray_job ADD COLUMN needs_all_steps BOOLEAN;
ALTER TABLE tray_job ADD COLUMN requested_by VARCHAR(255);
ALTER TABLE tray_job ADD COLUMN origin VARCHAR(32);
CREATE UNIQUE INDEX ux_tray_job_run ON tray_job (submitted_by, run_id);
-- Counts every dispatch and never goes down, unlike attempts, which a refusal gives back.
ALTER TABLE tray_job ADD COLUMN dispatches INTEGER DEFAULT 0 NOT NULL;
ALTER TABLE tray_job_attempt ADD COLUMN dispatch INTEGER;
-- The worker's key fingerprint when the job was sent to it. Other keys later: the server gets none for this dispatch.
ALTER TABLE tray_job ADD COLUMN run_keys_fingerprint VARCHAR(64);
-- Workers that couldn't reach the server for this job, as JSON {"worker":{"until","times"}}, and since when none could.
ALTER TABLE tray_job ADD COLUMN paused_workers TEXT;
ALTER TABLE tray_job ADD COLUMN server_unreachable_since TIMESTAMP WITH TIME ZONE;

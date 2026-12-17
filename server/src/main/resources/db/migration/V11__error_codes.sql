-- Why Tray gave a run or a job's attempt up, as a code next to the sentence (CWDI-340): worker_restarted, worker_gone or
-- not_reported. Null for every other error.
ALTER TABLE tray_run ADD COLUMN error_code VARCHAR(32);
ALTER TABLE tray_job ADD COLUMN error_code VARCHAR(32);
ALTER TABLE tray_job_attempt ADD COLUMN error_code VARCHAR(32);

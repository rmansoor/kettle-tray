-- CWDI-334: whom a job is for and which project it belongs to, as the submitter says. Without an owner the job
-- counts as its submitter's.
ALTER TABLE tray_job ADD COLUMN owner_name VARCHAR(128);
ALTER TABLE tray_job ADD COLUMN project_name VARCHAR(255);
CREATE INDEX ix_tray_job_state_owner ON tray_job (state, owner_name);
CREATE INDEX ix_tray_job_state_project ON tray_job (state, project_name);

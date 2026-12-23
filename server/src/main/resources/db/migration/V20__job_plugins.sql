-- CWDI-365: the plugins a job needs, as its submitter declared them (JSON: a list of {id, steps, jobEntries}), and,
-- while it waits because no worker has them, the ids of the plugins missing. Null for jobs that declared none.
ALTER TABLE tray_job ADD COLUMN plugins TEXT;
ALTER TABLE tray_job ADD COLUMN missing_plugins TEXT;

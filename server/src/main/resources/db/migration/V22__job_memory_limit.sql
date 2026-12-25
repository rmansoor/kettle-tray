-- CWDI-444: a job's own memory limit in MB, passed to the worker's memory guard. Null: Tray's default
-- (tray.runs.memory-limit-mb) applies.
ALTER TABLE tray_job ADD COLUMN memory_limit_mb INTEGER;

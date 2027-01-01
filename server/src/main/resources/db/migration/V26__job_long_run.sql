-- CWDI-652: a job its submitter tagged as a long run; with a worker pool for long runs (label pool=long) it runs only
-- there. Null: not tagged (its history may still make it a long run).
ALTER TABLE tray_job ADD COLUMN long_run BOOLEAN;

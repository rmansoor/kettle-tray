-- Dispatch (CWDI-189): workers that refused a job, as a JSON array of ids, so it isn't sent to them again.
ALTER TABLE tray_job ADD COLUMN excluded_workers TEXT;

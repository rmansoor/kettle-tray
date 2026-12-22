-- CWDI-328: why a queued job waits, as a code a caller can put into its own words. The words with details (worker
-- ids, settings) stay in placement, for administrators.
ALTER TABLE tray_job ADD COLUMN waiting_code VARCHAR(32);

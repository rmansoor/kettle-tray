-- Workers that keep failing rest for a while (CWDI-335). Portable SQL: runs on PostgreSQL and H2.
-- Only failures caused by the worker count: a run lost because it restarted, went away or never reported the run,
-- or a dispatch it couldn't be reached for or crashed on. A run that ends well resets the count.
CREATE TABLE tray_worker_rest (
    worker_id       VARCHAR(128) NOT NULL PRIMARY KEY,
    -- Failures in a row since the last rest or good run.
    fail_streak     INTEGER      NOT NULL,
    -- Rests in a row; each one is twice as long as the last, up to tray.placement.rest-max.
    rests           INTEGER      NOT NULL,
    rest_until      TIMESTAMP WITH TIME ZONE,
    -- The failures that started the current rest, and the last one, for the Tray page.
    rest_failures   INTEGER      NOT NULL,
    last_failure    VARCHAR(1024),
    last_failure_at TIMESTAMP WITH TIME ZONE
);

-- Labels a job would like its worker to have, e.g. the zone of its data (CWDI-335); requiredLabels stay a must.
ALTER TABLE tray_job ADD COLUMN preferred_labels TEXT;

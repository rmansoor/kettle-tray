-- CWDI-330: the worker installed with the server is approved for runs of the Pentaho Server once per key fingerprint.
-- A row here means that fingerprint was used; Tray never approves it by itself again.
CREATE TABLE tray_bundled_approval (
    fingerprint  VARCHAR(64)              NOT NULL PRIMARY KEY,
    worker_id    VARCHAR(128)             NOT NULL,
    approved_at  TIMESTAMP WITH TIME ZONE NOT NULL
);

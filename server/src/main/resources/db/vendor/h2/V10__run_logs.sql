-- Logs of ended runs (CWDI-250), compressed and then encrypted. One row for each run that ended, tied to its place in
-- the history: deleting the run deletes its log. The row stays without its data once a log has expired or had to make
-- room, so a worker that reports the run again doesn't bring the log back.
-- The only migration that differs between databases: H2's BYTEA ends at 1 MiB.

CREATE TABLE tray_run_log (
    worker_id      VARCHAR(128)  NOT NULL,
    carte_id       VARCHAR(128)  NOT NULL,
    state          VARCHAR(12)   NOT NULL,
    -- The run's end as its worker reported it; another end means that the run was started again.
    reported_end   TIMESTAMP WITH TIME ZONE,
    -- What the retention counts from: the run's end, or when Tray heard of it if the worker's clock can't be right.
    keep_from      TIMESTAMP WITH TIME ZONE NOT NULL,
    wanted_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    next_try_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    tries          INTEGER       NOT NULL,
    reason         VARCHAR(64),
    kept_at        TIMESTAMP WITH TIME ZONE,
    key_id         VARCHAR(16),
    shortened      BOOLEAN       NOT NULL,
    truncated      BOOLEAN       NOT NULL,
    size_bytes     BIGINT        NOT NULL,
    log_data       BLOB,
    details_data   BLOB,
    PRIMARY KEY (worker_id, carte_id),
    FOREIGN KEY (worker_id, carte_id) REFERENCES tray_run (worker_id, carte_id) ON DELETE CASCADE
);

CREATE INDEX ix_tray_run_log_due ON tray_run_log (state, next_try_at);
CREATE INDEX ix_tray_run_log_age ON tray_run_log (state, keep_from);

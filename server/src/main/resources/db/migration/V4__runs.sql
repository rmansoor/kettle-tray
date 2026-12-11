-- Run history (CWDI-175): every transformation and job a worker reports in its heartbeats.
-- Portable SQL: runs on PostgreSQL and H2.

CREATE TABLE tray_run (
    worker_id      VARCHAR(128)  NOT NULL,
    carte_id       VARCHAR(128)  NOT NULL,
    tray_job_id    VARCHAR(36),
    kind           VARCHAR(8)    NOT NULL,
    name           VARCHAR(255)  NOT NULL,
    state          VARCHAR(16)   NOT NULL,
    status         VARCHAR(64)   NOT NULL,
    error          TEXT,
    started_at     TIMESTAMP WITH TIME ZONE,
    ended_at       TIMESTAMP WITH TIME ZONE,
    first_seen_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    -- Newest-first order and paging: startedAt when known, else when Tray first heard of the run.
    sort_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (worker_id, carte_id)
);

CREATE INDEX ix_tray_run_sort ON tray_run (sort_at, worker_id, carte_id);
CREATE INDEX ix_tray_run_updated ON tray_run (updated_at);
CREATE INDEX ix_tray_run_job ON tray_run (tray_job_id);

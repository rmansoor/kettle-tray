-- Worker metric roll-ups (CWDI-176). Each heartbeat adds to one 1-minute bucket (resolution 'm', kept 7 days) and
-- one 1-hour bucket ('h', kept 90 days). Buckets keep sums and counts rather than averages, so buckets can be
-- folded into coarser steps exactly. load_max is -1 while no sample carried a load average.

CREATE TABLE tray_metric (
    worker_id     VARCHAR(128) NOT NULL,
    resolution    CHAR(1)      NOT NULL,
    bucket        TIMESTAMP WITH TIME ZONE NOT NULL,
    samples       INTEGER      NOT NULL,
    load_samples  INTEGER      NOT NULL,
    load_sum      DOUBLE PRECISION NOT NULL,
    load_max      DOUBLE PRECISION NOT NULL,
    heap_sum      BIGINT       NOT NULL,
    heap_max      BIGINT       NOT NULL,
    slots_sum     BIGINT       NOT NULL,
    slots_max     INTEGER      NOT NULL,
    threads_sum   BIGINT       NOT NULL,
    threads_max   INTEGER      NOT NULL,
    PRIMARY KEY (worker_id, resolution, bucket)
);

CREATE INDEX ix_tray_metric_age ON tray_metric (resolution, bucket);

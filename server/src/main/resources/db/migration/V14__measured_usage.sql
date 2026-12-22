-- CWDI-368: workers can report each run's own processor time and allocated memory, measured from the run's threads.
-- cpu_measured says whether cpu_ms is that figure or Tray's estimate; allocated_bytes is only ever measured.
ALTER TABLE tray_pipeline_run ADD COLUMN cpu_measured BOOLEAN DEFAULT FALSE NOT NULL;
ALTER TABLE tray_pipeline_run ADD COLUMN allocated_bytes BIGINT;

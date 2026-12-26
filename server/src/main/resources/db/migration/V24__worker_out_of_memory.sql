-- CWDI-451: the marker time of the last out-of-memory exit a worker reported, so the same marker counts once.
ALTER TABLE tray_worker ADD COLUMN last_oom_at TIMESTAMP WITH TIME ZONE;

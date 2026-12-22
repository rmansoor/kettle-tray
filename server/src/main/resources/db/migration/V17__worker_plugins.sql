-- The plugins a worker reported at registration (CWDI-364), as JSON: a list of {id, version, source, folder, steps,
-- jobEntries}. Replaced at each registration; null for workers whose plugin reports none.
ALTER TABLE tray_worker ADD COLUMN plugins TEXT;

-- What a worker's Tray plugin can do (CWDI-217), comma-separated, e.g. "signed-dispatch": Tray then signs its calls to
-- the worker with the worker secret instead of using a Carte login. Null for workers from older plugins.
ALTER TABLE tray_worker ADD COLUMN capabilities VARCHAR(1024);

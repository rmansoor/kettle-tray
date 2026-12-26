-- CWDI-459: a restart an admin asked for on the Tray page, and what the worker said about it afterwards.
ALTER TABLE tray_worker ADD COLUMN restart_asked_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE tray_worker ADD COLUMN restart_asked_by VARCHAR(200);
ALTER TABLE tray_worker ADD COLUMN restart_note VARCHAR(300);
ALTER TABLE tray_worker ADD COLUMN restart_note_at TIMESTAMP WITH TIME ZONE;

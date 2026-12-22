-- CWDI-329: a preview of the Pentaho Server's designer. Previews go first, are not held back by fair sharing, and may
-- use the slots kept for them (tray.dispatch.preview-slots). Null for every other job.
ALTER TABLE tray_job ADD COLUMN preview BOOLEAN;

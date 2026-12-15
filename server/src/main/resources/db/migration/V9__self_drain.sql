-- The worker drained itself because it is shutting down (CWDI-181). Kept apart from desired_state, which is what an
-- admin wants, so registering again clears this one and leaves an admin's drain in place.
ALTER TABLE tray_worker ADD COLUMN self_drained BOOLEAN DEFAULT FALSE NOT NULL;

-- CWDI-366: plugin packages uploaded to Tray, the plugins each worker label must have, and how each worker's update goes.
CREATE TABLE tray_plugin_package (
  sha256      CHAR(64)                 PRIMARY KEY,
  plugin_id   VARCHAR(64)              NOT NULL,
  version     VARCHAR(64)              NOT NULL,
  kind        VARCHAR(16)              NOT NULL,
  file_name   VARCHAR(200)             NOT NULL,
  size_bytes  BIGINT                   NOT NULL,
  uploaded_at TIMESTAMP WITH TIME ZONE NOT NULL,
  uploaded_by VARCHAR(200)             NOT NULL,
  CONSTRAINT tray_plugin_package_version UNIQUE (plugin_id, version)
);

-- selector: "*" for every worker, or "key=value" for the workers with that label
CREATE TABLE tray_wanted_set (
  selector      VARCHAR(200)             PRIMARY KEY,
  remove_others BOOLEAN                  NOT NULL,
  updated_at    TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_by    VARCHAR(200)             NOT NULL
);

CREATE TABLE tray_wanted_plugin (
  selector  VARCHAR(200) NOT NULL REFERENCES tray_wanted_set (selector) ON DELETE CASCADE,
  plugin_id VARCHAR(64)  NOT NULL,
  version   VARCHAR(64)  NOT NULL,
  PRIMARY KEY (selector, plugin_id)
);

-- The worker's last report on an update: which wanted set (a fingerprint), its state, a message and the runs it waits for.
ALTER TABLE tray_worker ADD COLUMN plugin_sync_wanted VARCHAR(64);
ALTER TABLE tray_worker ADD COLUMN plugin_sync_state VARCHAR(24);
ALTER TABLE tray_worker ADD COLUMN plugin_sync_message VARCHAR(500);
ALTER TABLE tray_worker ADD COLUMN plugin_sync_waiting_runs INT;
ALTER TABLE tray_worker ADD COLUMN plugin_sync_at TIMESTAMP WITH TIME ZONE;

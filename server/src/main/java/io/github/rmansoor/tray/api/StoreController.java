package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.config.TrayProperties;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.Locale;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * CWDI-463: GET /api/v1/store (admin): which database Tray keeps its data in, and whether moving to another one would
 * lose work. Says the database's product and version only, never its URL, user or password.
 */
@RestController
@RequestMapping("/api/v1")
class StoreController {

  /**
   * @param database the product, e.g. PostgreSQL or H2
   * @param version the product's version
   * @param mode Tray's mode: production or evaluation
   * @param queued jobs waiting for a worker
   * @param dispatched jobs sent to a worker that hasn't said it started them
   * @param running jobs running
   * @param safeToSwitch nothing queued, dispatched or running: stopping Tray and starting it on another database loses
   *     no work (history, metrics and kept logs stay behind)
   */
  record StoreStatus(String database, String version, String mode, int queued, int dispatched, int running,
      boolean safeToSwitch) {}

  private final DataSource dataSource;
  private final JdbcClient jdbc;
  private final TrayProperties props;

  StoreController(DataSource dataSource, JdbcClient jdbc, TrayProperties props) {
    this.dataSource = dataSource;
    this.jdbc = jdbc;
    this.props = props;
  }

  @GetMapping("/store")
  StoreStatus store() throws java.sql.SQLException {
    String product;
    String version;
    try (Connection c = dataSource.getConnection()) {
      DatabaseMetaData md = c.getMetaData();
      product = md.getDatabaseProductName();
      version = md.getDatabaseProductVersion();
    }
    int queued = count("QUEUED");
    int dispatched = count("DISPATCHED");
    int running = count("RUNNING");
    return new StoreStatus(product, version, props.mode().name().toLowerCase(Locale.ROOT), queued, dispatched, running,
        queued + dispatched + running == 0);
  }

  private int count(String state) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_job WHERE state = ?").param(state).query(Integer.class).single();
  }
}

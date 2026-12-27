package io.github.rmansoor.tray.jobs;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Reading a transformation's rows on a worker (CWDI-332). The limits are the most a caller may ask for; a caller can
 * ask for less, not more.
 *
 * @param maxRows the most rows one read sends
 * @param maxBytes the most bytes of rows one read sends, as JSON lines
 * @param maxSeconds the most time one read may take, from asking the worker to its last row
 * @param maxConcurrent how many reads Tray relays at once; more are refused with 503 until one ends
 * @param scanWaitSeconds how long a data service scan waits for a free worker slot before 503 (CWDI-492)
 */
@ConfigurationProperties("tray.rows")
public record RowsProperties(
    @DefaultValue("100000") long maxRows,
    @DefaultValue("67108864") long maxBytes,
    @DefaultValue("300") int maxSeconds,
    @DefaultValue("4") int maxConcurrent,
    @DefaultValue("10") int scanWaitSeconds) {

  /** What the worker's plugin accepts at most, whatever Tray asks. */
  static final long WORKER_MAX_ROWS = 10_000_000L;
  static final long WORKER_MAX_BYTES = 2L * 1024 * 1024 * 1024;
  static final int WORKER_MAX_SECONDS = 3600;

  public RowsProperties {
    if (maxRows < 1 || maxRows > WORKER_MAX_ROWS) {
      throw new IllegalArgumentException("tray.rows.max-rows must be from 1 to " + WORKER_MAX_ROWS);
    }
    if (maxBytes < 1 || maxBytes > WORKER_MAX_BYTES) {
      throw new IllegalArgumentException("tray.rows.max-bytes must be from 1 to " + WORKER_MAX_BYTES);
    }
    if (maxSeconds < 1 || maxSeconds > WORKER_MAX_SECONDS) {
      throw new IllegalArgumentException("tray.rows.max-seconds must be from 1 to " + WORKER_MAX_SECONDS);
    }
    if (maxConcurrent < 1) {
      throw new IllegalArgumentException("tray.rows.max-concurrent must be at least 1");
    }
    if (scanWaitSeconds < 0 || scanWaitSeconds > 300) {
      throw new IllegalArgumentException("tray.rows.scan-wait-seconds must be from 0 to 300");
    }
  }

  public static RowsProperties defaults() {
    return new RowsProperties(100_000, 64L * 1024 * 1024, 300, 4, 10);
  }
}

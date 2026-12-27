package io.github.rmansoor.tray.jobs;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The most a data service scan may ask for (CWDI-513): a scan reads all of a service's rows for one SQL query, so it
 * has its own limits, higher than those of a plain read of rows ({@link RowsProperties}), which stay as they are. The
 * defaults match Helix Data Services' own (scan.maxRows, scan.maxBytes, scan.maxSeconds). A scan may ask for less,
 * not more; asking for more is refused with the setting's name.
 *
 * @param maxRows the most rows one scan sends
 * @param maxBytes the most bytes one scan sends, as Arrow
 * @param maxSeconds the most time one scan may take
 */
@ConfigurationProperties("tray.scans")
public record ScanProperties(
    @DefaultValue("1000000") long maxRows,
    @DefaultValue("1073741824") long maxBytes,
    @DefaultValue("600") int maxSeconds) {

  public ScanProperties {
    if (maxRows < 1 || maxRows > RowsProperties.WORKER_MAX_ROWS) {
      throw new IllegalArgumentException("tray.scans.max-rows must be from 1 to " + RowsProperties.WORKER_MAX_ROWS);
    }
    if (maxBytes < 1 || maxBytes > RowsProperties.WORKER_MAX_BYTES) {
      throw new IllegalArgumentException("tray.scans.max-bytes must be from 1 to " + RowsProperties.WORKER_MAX_BYTES);
    }
    if (maxSeconds < 1 || maxSeconds > RowsProperties.WORKER_MAX_SECONDS) {
      throw new IllegalArgumentException("tray.scans.max-seconds must be from 1 to "
          + RowsProperties.WORKER_MAX_SECONDS);
    }
  }

  public static ScanProperties defaults() {
    return new ScanProperties(1_000_000, 1L << 30, 600);
  }
}

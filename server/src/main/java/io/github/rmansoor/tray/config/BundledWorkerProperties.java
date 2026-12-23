package io.github.rmansoor.tray.config;

import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The worker installed together with Tray and the Pentaho Server on one machine ({@code tray.bundled-worker.*}). The
 * server's first start makes the worker's keys and writes their fingerprint here, so Tray approves runs of the Pentaho
 * Server on that worker without a person comparing fingerprints. It is approved once, and only when everything holds:
 * this worker id, exactly these keys, a loopback address, registered from this machine, server runs only.
 *
 * @param workerId the bundled worker's id; empty: there is no bundled worker
 * @param fingerprint the fingerprint of the keys made at the first start, as the worker writes it in its log
 */
@ConfigurationProperties("tray.bundled-worker")
public record BundledWorkerProperties(@DefaultValue("") String workerId, @DefaultValue("") String fingerprint) {

  public BundledWorkerProperties {
    workerId = workerId == null ? "" : workerId.trim();
    fingerprint = normal(fingerprint);
    if (workerId.isEmpty() != fingerprint.isEmpty()) {
      throw new IllegalArgumentException(
          "tray.bundled-worker.worker-id and tray.bundled-worker.fingerprint are set together, or neither");
    }
    if (!fingerprint.isEmpty() && !fingerprint.matches("[0-9a-f]{32}")) {
      throw new IllegalArgumentException("tray.bundled-worker.fingerprint isn't a fingerprint of a worker's keys");
    }
  }

  /** True when a bundled worker is set up. */
  public boolean configured() {
    return !workerId.isEmpty();
  }

  /** Without spaces, colons or dashes, in lower case. */
  public static String normal(String fingerprint) {
    return fingerprint == null ? "" : fingerprint.replaceAll("[\\s:-]", "").toLowerCase(Locale.ROOT);
  }
}

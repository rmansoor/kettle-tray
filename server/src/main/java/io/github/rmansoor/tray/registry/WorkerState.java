package io.github.rmansoor.tray.registry;

/**
 * {@code PENDING → ONLINE ⇄ STALE → OFFLINE}, and {@code ONLINE ⇄ DRAINING}. Any state can move to
 * {@code DEREGISTERED}; registering again returns a worker to ONLINE (or PENDING in approval mode).
 */
public enum WorkerState {
  PENDING,
  ONLINE,
  DRAINING,
  STALE,
  OFFLINE,
  DEREGISTERED;

  /** States that still send heartbeats and hold a lease. */
  public boolean isLive() {
    return this == PENDING || this == ONLINE || this == DRAINING || this == STALE;
  }

  /** States whose slots count toward the environment's capacity. */
  public boolean isServing() {
    return this == ONLINE || this == DRAINING;
  }
}

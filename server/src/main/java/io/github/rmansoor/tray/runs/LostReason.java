package io.github.rmansoor.tray.runs;

import java.util.Locale;

/** Why Tray gave up a run or an attempt of a job (contract: ErrorCode). Readers put it into their own words. */
public enum LostReason {
  /** The worker registered from a new process, which doesn't have the old one's runs. */
  WORKER_RESTARTED,
  /** The worker went offline or deregistered. */
  WORKER_GONE,
  /** Tray sent the job, and its worker didn't report the run within the ack timeout. */
  NOT_REPORTED;

  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }
}

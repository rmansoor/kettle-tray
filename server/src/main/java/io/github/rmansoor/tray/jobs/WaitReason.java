package io.github.rmansoor.tray.jobs;

import java.util.Locale;

/**
 * Why a queued job waits (CWDI-328), as a code callers put into their own words for anyone who may see the job. The
 * job's placement has the details (worker ids, settings), which are for administrators only. A job never fails for
 * want of a worker: it waits until its caller's waiting limit, and starts as soon as a worker can take it.
 */
public enum WaitReason {
  /** No worker is connected: none registered, or none online. */
  NO_WORKER,
  /** Every worker that could run it is busy, or resting after failed runs. */
  ALL_BUSY,
  /** Workers are connected, but none has what the job needs (labels, such as the Kettle line). */
  NO_MATCHING_WORKER,
  /**
   * Workers that could run it lack plugins it needs (CWDI-365); the job names them. With a time limit, it fails once
   * the limit has passed since it was submitted.
   */
  MISSING_PLUGINS,
  /** Fair sharing holds it back: its owner or project already has as many jobs running as allowed (CWDI-334). */
  HELD_FAIR_SHARE,
  /** The workers that could run it didn't start it; they are asked again after a pause. */
  WORKERS_REFUSED,
  /**
   * Tray may not use the workers that could run it until an administrator changes a setting, or approves a worker for
   * runs of the Pentaho Server.
   */
  SETTING_MISSING,
  /** A run of the Pentaho Server: the workers couldn't reach the server, and are asked again after a pause. */
  SERVER_UNREACHABLE,
  /**
   * The workers that could run it have high memory and take no new runs for now (CWDI-445); they are asked again
   * after a short pause.
   */
  MEMORY_HIGH,
  /**
   * A long run (CWDI-652): it runs only on the workers for long runs (label {@code pool=long}), and none of them is
   * online.
   */
  NO_LONG_RUN_WORKER;

  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }
}

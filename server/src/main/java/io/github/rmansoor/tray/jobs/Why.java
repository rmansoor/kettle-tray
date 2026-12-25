package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.runs.LostReason;

/**
 * Why a job or an attempt ended as it did: a sentence and a code. Of a run of the Pentaho Server only the code is ever
 * stored ({@link JobRepository}), because the sentence can quote Kettle, and Kettle can quote a value.
 *
 * @param code for a server run
 * @param lost the code also counts for every other job
 */
public record Why(String text, String code, boolean lost) {

  public static final String RUN_FAILED = "run_failed";
  /** The worker's memory guard stopped the run (CWDI-444). */
  public static final String MEMORY_GUARD = "memory_guard";
  /** The worker's memory guard stopped a run without a limit for holding more than its share (CWDI-450). */
  public static final String MEMORY_SHARE = "memory_share";

  /** Whether a worker's failure code is one Tray takes from it (CWDI-444, CWDI-450). */
  public static boolean fromMemoryGuard(String code) {
    return MEMORY_GUARD.equals(code) || MEMORY_SHARE.equals(code);
  }
  public static final String RUN_STOPPED = "run_stopped";
  public static final String RUN_REJECTED = "run_rejected";
  public static final String RUN_REFUSED = "run_refused";
  public static final String SERVER_UNREACHABLE = "server_unreachable";
  /** The Pentaho Server was over its limit and said when to ask again (CWDI-435). */
  public static final String SERVER_BUSY = "server_busy";
  /** The worker's memory was high and it took no new runs (CWDI-445). The job waits; nothing is wrong with it. */
  public static final String MEMORY_HIGH = "memory_high";
  public static final String TIMED_OUT = "timed_out";
  public static final String CANCELLED = "cancelled";
  /** No worker had the plugins the job needs within its time limit (CWDI-365). */
  public static final String MISSING_PLUGINS = "missing_plugins";

  /** Nothing went wrong. */
  public static final Why NONE = new Why(null, null, false);

  public static Why of(String code, String text) {
    return new Why(text, code, false);
  }

  /** A code that counts for every job, not only a server run (CWDI-444: memory_guard). */
  public static Why forEveryJob(String code, String text) {
    return new Why(text, code, true);
  }

  public static Why lost(LostReason reason, String text) {
    return new Why(text, reason.wire(), true);
  }

  String codeOfOtherJobs() {
    return lost ? code : null;
  }
}

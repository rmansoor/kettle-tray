package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.api.Dtos.LastExit;
import io.github.rmansoor.tray.config.OomProperties;
import io.github.rmansoor.tray.runs.LostReason;
import java.sql.Timestamp;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * CWDI-451: a worker whose last process ran out of memory says so when it registers again. The runs, attempts and
 * jobs Tray lost from it then, as gone or restarted, get the code {@code worker_out_of_memory} and words that say so.
 * Nothing is tried again that wasn't already: whether a job is tried again stays its own {@code maxAttempts}.
 */
@Component
public class OutOfMemoryAttribution {

  public static final String WORDS = "The worker ran out of memory and stopped; the run did not finish. Set a memory "
      + "limit or run it again. The job can be set to try again on another worker (maxAttempts).";

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final String CODE = LostReason.WORKER_OUT_OF_MEMORY.wire();
  private static final String GONE = LostReason.WORKER_GONE.wire();
  private static final String RESTARTED = LostReason.WORKER_RESTARTED.wire();

  private final JdbcClient jdbc;
  private final OomProperties props;

  public OutOfMemoryAttribution(JdbcClient jdbc, OomProperties props) {
    this.jdbc = jdbc;
    this.props = props;
  }

  /**
   * Called in the registration's transaction, after the worker's secret was checked and the runs of its previous
   * process were ended. {@code previousStartedAt}: when that process started, as it registered then.
   * A marker older than that is a leftover, and one Tray has had before counts once; both are ignored and logged.
   */
  public void attribute(String workerId, LastExit exit, Instant previousStartedAt, Instant now) {
    if (exit == null || !"out_of_memory".equals(exit.reason())) {
      return;
    }
    Instant at = exit.at();
    if (previousStartedAt != null && at.isBefore(previousStartedAt)) {
      audit.warn("worker={} reported running out of memory at {}, before its previous process started ({}): a "
          + "leftover marker, ignored", workerId, at, previousStartedAt);
      return;
    }
    if (at.isAfter(now.plusSeconds(60))) {
      audit.warn("worker={} reported running out of memory at {}, later than now: ignored", workerId, at);
      return;
    }
    // Once per marker: the update only goes through for a marker newer than the last one taken.
    int fresh = jdbc.sql("""
            UPDATE tray_worker SET last_oom_at = ?
            WHERE worker_id = ? AND (last_oom_at IS NULL OR last_oom_at < ?)""")
        .params(ts(at), workerId, ts(at))
        .update();
    if (fresh == 0) {
      audit.warn("worker={} reported running out of memory at {} again: already taken, ignored", workerId, at);
      return;
    }
    // Tray notices a stopped worker some time after it stopped, and the marker's time is only near the stop: the window
    // runs from a little before it to a little after, never before the process started.
    Instant from = at.minus(props.attributionWindow());
    if (previousStartedAt != null && from.isBefore(previousStartedAt)) {
      from = previousStartedAt;
    }
    Instant to = at.plus(props.attributionWindow());
    // The runs of the process that ran out of memory, ended as this registration came in, are its runs whatever the
    // time; others, when Tray lost them within the window.
    int runs = jdbc.sql("""
            UPDATE tray_run SET error_code = ?, error = ?
            WHERE worker_id = ? AND state = 'lost' AND error_code IN (?, ?)
              AND ((updated_at >= ? AND updated_at <= ?) OR (error_code = ? AND updated_at = ?))""")
        .params(CODE, WORDS, workerId, GONE, RESTARTED, ts(from), ts(to), RESTARTED, ts(now))
        .update();
    int attempts = jdbc.sql("""
            UPDATE tray_job_attempt SET error_code = ?,
              error = CASE WHEN error IS NULL THEN NULL ELSE CAST(? AS TEXT) END
            WHERE worker_id = ? AND outcome = 'LOST' AND error_code IN (?, ?)
              AND ((ended_at >= ? AND ended_at <= ?) OR (error_code = ? AND ended_at = ?))""")
        .params(CODE, WORDS, workerId, GONE, RESTARTED, ts(from), ts(to), RESTARTED, ts(now))
        .update();
    int jobs = jdbc.sql("""
            UPDATE tray_job SET error_code = ?,
              error = CASE WHEN source_type = 'server' THEN error
                ELSE 'attempt ' || attempts || ' of ' || max_attempts || ' lost: ' || CAST(? AS TEXT) END
            WHERE worker_id = ? AND state = 'LOST' AND error_code IN (?, ?)
              AND ((ended_at >= ? AND ended_at <= ?) OR (error_code = ? AND ended_at = ?))""")
        .params(CODE, WORDS, workerId, GONE, RESTARTED, ts(from), ts(to), RESTARTED, ts(now))
        .update();
    audit.warn("worker={} ran out of memory at {}: {} run(s), {} attempt(s) and {} job(s) it lost now say so",
        workerId, at, runs, attempts, jobs);
  }

  /**
   * Whether the worker ran out of memory after Tray sent it a run at {@code sentAt} (within the window before it, as
   * the clocks of Tray and the worker may differ). For a run the worker never reported: it filled the memory before
   * the worker's first heartbeat, and the new process doesn't have it.
   */
  public boolean ranOutOfMemoryAfter(String workerId, Instant sentAt) {
    Timestamp last = jdbc.sql("SELECT last_oom_at FROM tray_worker WHERE worker_id = ?")
        .param(workerId).query(Timestamp.class).optional().orElse(null);
    return last != null && !last.toInstant().isBefore(sentAt.minus(props.attributionWindow()));
  }

  private static Timestamp ts(Instant i) {
    return i == null ? null : Timestamp.from(i);
  }
}

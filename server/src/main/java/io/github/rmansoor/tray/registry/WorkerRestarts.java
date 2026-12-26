package io.github.rmansoor.tray.registry;

import io.github.rmansoor.tray.api.Dtos.RestartNote;
import io.github.rmansoor.tray.api.Dtos.WorkerRestartInfo;
import io.github.rmansoor.tray.jobs.WorkerRestartCall;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Restarts of workers that admins asked for on the Tray page (CWDI-459). One at a time per worker. A restart is under
 * way from the ask until the worker registers again (done) or {@link #GIVE_UP} has passed (failed); both end in the
 * audit log, with who asked. A worker says how it went in every registration of the restarted process, such as runs
 * that didn't stop; the page shows that until the worker's process really restarts.
 */
@Component
public class WorkerRestarts {

  static final Duration GIVE_UP = Duration.ofMinutes(3);
  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  private final JdbcClient jdbc;
  private final WorkerRestartCall call;
  private final WorkerRepository workers;
  private final Clock clock;

  WorkerRestarts(JdbcClient jdbc, WorkerRestartCall call, WorkerRepository workers, Clock clock) {
    this.jdbc = jdbc;
    this.call = call;
    this.workers = workers;
    this.clock = clock;
  }

  private record Row(Instant askedAt, String askedBy, String note, Instant noteAt) {}

  private Optional<Row> row(String workerId) {
    return jdbc.sql("SELECT restart_asked_at, restart_asked_by, restart_note, restart_note_at FROM tray_worker "
            + "WHERE worker_id = ?")
        .param(workerId)
        .query((rs, i) -> new Row(instant(rs.getObject(1, OffsetDateTime.class)), rs.getString(2), rs.getString(3),
            instant(rs.getObject(4, OffsetDateTime.class))))
        .optional();
  }

  /** An admin asks the worker to restart. The worker is called outside any transaction: it may take a moment. */
  public io.github.rmansoor.tray.api.Dtos.WorkerRestartStarted restart(String workerId, String actor) {
    String who = clean(actor);
    workers.find(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    Instant now = clock.instant();
    // Claimed first, so two admins at once can't both call the worker.
    int claimed = jdbc.sql("""
            UPDATE tray_worker SET restart_asked_at = ?, restart_asked_by = ?
            WHERE worker_id = ? AND (restart_asked_at IS NULL OR restart_asked_at < ?)""")
        .params(ts(now), who, workerId, ts(now.minus(GIVE_UP)))
        .update();
    if (claimed == 0) {
      audit.info("worker={} restart asked by {}: refused, already restarting", workerId, who);
      throw WorkerRestartCall.alreadyRestarting();
    }
    int stopping;
    try {
      stopping = call.restart(workerId, who);
    } catch (ApiException e) {
      jdbc.sql("UPDATE tray_worker SET restart_asked_at = NULL, restart_asked_by = NULL "
          + "WHERE worker_id = ? AND restart_asked_at = ?").params(workerId, ts(now)).update();
      audit.info("worker={} restart asked by {} failed: {}", workerId, who, e.code());
      throw e;
    }
    audit.info("worker={} restart asked by {}: {} run(s) will stop", workerId, who, stopping);
    return new io.github.rmansoor.tray.api.Dtos.WorkerRestartStarted(workerId, stopping);
  }

  /** Whether the worker answers on its address now, for the page to offer a restart of an OFFLINE worker. */
  public io.github.rmansoor.tray.api.Dtos.WorkerReachable reachable(String workerId) {
    WorkerRestartCall.Ping p = call.ping(workerId);
    return new io.github.rmansoor.tray.api.Dtos.WorkerReachable(p.reachable(), p.reachable() ? p.restarting() : null,
        p.reachable() ? null : p.why());
  }

  /**
   * The worker registered, with its own secret. A note means the process restarted in place: that ends a restart
   * under way, and a note worth showing is kept. Without one, the process started afresh and nothing is shown.
   */
  void registered(String workerId, RestartNote note, Instant now) {
    Row r = row(workerId).orElse(null);
    if (r == null) {
      return;
    }
    if (r.askedAt() != null && note != null) {
      audit.info("worker={} restart asked by {} done: re-registered at {}{}", workerId, r.askedBy(), now,
          note.runsNotStopped() != null && note.runsNotStopped() > 0 || note.message() != null
              ? "; " + clean(note.message() != null ? note.message() : note.runsNotStopped() + " run(s) didn't stop")
              : "");
    }
    String show = note == null ? null : note.message() != null ? clean(note.message())
        : note.runsNotStopped() != null && note.runsNotStopped() > 0 ? note.runsNotStopped() + " run(s) didn't stop; "
            + "restart the worker's process" : null;
    boolean ends = note != null && r.askedAt() != null;
    jdbc.sql("""
            UPDATE tray_worker SET restart_note = ?, restart_note_at = ?,
              restart_asked_at = CASE WHEN ? THEN NULL ELSE restart_asked_at END,
              restart_asked_by = CASE WHEN ? THEN NULL ELSE restart_asked_by END
            WHERE worker_id = ?""")
        .params(show, show == null ? null : ts(r.noteAt() != null && show.equals(r.note()) ? r.noteAt() : now),
            ends, ends, workerId)
        .update();
  }

  /** Restarts the worker didn't finish by registering again within {@link #GIVE_UP} end as failed. */
  void giveUp(Instant now) {
    List<String[]> late = jdbc.sql("SELECT worker_id, restart_asked_by FROM tray_worker WHERE restart_asked_at < ?")
        .param(ts(now.minus(GIVE_UP)))
        .query((rs, i) -> new String[] {rs.getString(1), rs.getString(2)})
        .list();
    for (String[] w : late) {
      int ended = jdbc.sql("UPDATE tray_worker SET restart_asked_at = NULL, restart_asked_by = NULL "
          + "WHERE worker_id = ? AND restart_asked_at < ?").params(w[0], ts(now.minus(GIVE_UP))).update();
      if (ended > 0) {
        audit.warn("worker={} restart asked by {} failed: it didn't register again within {} min", w[0], w[1],
            GIVE_UP.toMinutes());
      }
    }
  }

  /** For the worker's view; null when there is nothing to show. */
  WorkerRestartInfo describe(String workerId) {
    Row r = row(workerId).orElse(null);
    if (r == null || r.askedAt() == null && r.note() == null) {
      return null;
    }
    boolean going = r.askedAt() != null && r.askedAt().isAfter(clock.instant().minus(GIVE_UP));
    if (!going && r.note() == null) {
      return null;
    }
    return new WorkerRestartInfo(going, going ? r.askedBy() : null, going ? r.askedAt() : null, r.note(), r.noteAt());
  }

  private static String clean(String s) {
    String c = s == null || s.isBlank() ? "an admin" : s.replaceAll("\\p{Cntrl}", "?");
    return c.length() > 200 ? c.substring(0, 200) : c;
  }

  private static Timestamp ts(Instant i) {
    return i == null ? null : Timestamp.from(i);
  }

  private static Instant instant(OffsetDateTime t) {
    return t == null ? null : t.toInstant();
  }
}

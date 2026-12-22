package io.github.rmansoor.tray.registry;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workers that keep failing rest for a while (CWDI-335): after {@code tray.placement.rest-after} failures in a row that
 * the worker caused, Tray sends it no new runs for {@code rest-min}; each rest in a row is twice as long, up to
 * {@code rest-max}. A run that ends well, or an admin's clear, ends it. Placement still uses a resting worker when it is
 * the only one that could take a job, so the queue never gets stuck.
 *
 * <p>Only failures of the worker count, never of the pipeline: a run lost because the worker restarted, went away or
 * never reported it, and a dispatch the worker couldn't be reached for or crashed on. One incident often loses several
 * runs at once (a restart loses every run it held), so failures with the same cause within {@link #SAME_INCIDENT} count
 * once.
 */
@Service
public class WorkerRest {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  static final Duration SAME_INCIDENT = Duration.ofSeconds(30);

  /** A worker's rest, for the API. */
  public record Rest(Instant until, int failures, String lastFailure) {}

  private final JdbcClient jdbc;
  private final WorkerRepository workers;
  private final Clock clock;
  private final int restAfter;
  private final Duration restMin;
  private final Duration restMax;

  public WorkerRest(JdbcClient jdbc, WorkerRepository workers, Clock clock,
      @Value("${tray.placement.rest-after:3}") int restAfter,
      @Value("${tray.placement.rest-min:5m}") Duration restMin,
      @Value("${tray.placement.rest-max:1h}") Duration restMax) {
    this.jdbc = jdbc;
    this.workers = workers;
    this.clock = clock;
    this.restAfter = Math.max(1, restAfter);
    this.restMin = restMin;
    this.restMax = restMax.compareTo(restMin) < 0 ? restMin : restMax;
  }

  /** The worker caused a failure. {@code cause} is a short code: the same code within 30 s is the same incident. */
  @Transactional
  public void failed(String workerId, String cause, String why) {
    Instant now = clock.instant();
    String text = cut(cause + ": " + why);
    Row r = find(workerId).orElse(null);
    if (r == null) {
      jdbc.sql("""
              INSERT INTO tray_worker_rest (worker_id, fail_streak, rests, rest_until, rest_failures, last_failure,
                last_failure_at)
              VALUES (?, 0, 0, NULL, 0, NULL, NULL)""")
          .param(workerId)
          .update();
      r = new Row(0, 0, null, 0, null, null);
    }
    if (r.lastFailure() != null && r.lastFailure().startsWith(cause + ": ") && r.lastFailureAt() != null
        && r.lastFailureAt().plus(SAME_INCIDENT).isAfter(now)) {
      return; // the same incident, already counted
    }
    int streak = r.streak() + 1;
    if (streak < restAfter) {
      jdbc.sql("UPDATE tray_worker_rest SET fail_streak = ?, last_failure = ?, last_failure_at = ? WHERE worker_id = ?")
          .params(streak, text, ts(now), workerId)
          .update();
      return;
    }
    int rests = r.rests() + 1;
    Duration length = restMin.multipliedBy(1L << Math.min(20, rests - 1));
    if (length.compareTo(restMax) > 0) {
      length = restMax;
    }
    Instant until = now.plus(length);
    jdbc.sql("""
            UPDATE tray_worker_rest SET fail_streak = 0, rests = ?, rest_until = ?, rest_failures = ?, last_failure = ?,
              last_failure_at = ?
            WHERE worker_id = ?""")
        .params(rests, ts(until), streak, text, ts(now), workerId)
        .update();
    event(workerId, now, "resting until " + until + " after " + streak + " failed runs in a row", "tray");
    audit.info("worker {} rests until {} after {} failed runs in a row; last: {}", workerId, until, streak, text);
  }

  /** The worker ran something to its end: the count and the doubling start over, and a rest ends. */
  @Transactional
  public void succeeded(String workerId) {
    jdbc.sql("""
            UPDATE tray_worker_rest SET fail_streak = 0, rests = 0, rest_until = NULL
            WHERE worker_id = ? AND (fail_streak > 0 OR rests > 0 OR rest_until IS NOT NULL)""")
        .param(workerId)
        .update();
  }

  /** An admin ends the worker's rest and its count; true when there was anything to clear. */
  @Transactional
  public boolean clear(String workerId, String actor) {
    boolean changed = jdbc.sql("""
            UPDATE tray_worker_rest SET fail_streak = 0, rests = 0, rest_until = NULL
            WHERE worker_id = ? AND (fail_streak > 0 OR rests > 0 OR rest_until IS NOT NULL)""")
        .param(workerId)
        .update() == 1;
    if (changed) {
      event(workerId, clock.instant(), "rest cleared", actor);
      audit.info("worker {} rest cleared by {}", workerId, actor);
    }
    return changed;
  }

  /** In the worker's history, without a change of state. */
  private void event(String workerId, Instant at, String reason, String actor) {
    workers.find(workerId).ifPresent(w -> workers.insertEvent(workerId, at, w.state(), w.state(), reason, actor));
  }

  /** The worker's rest now, if it rests. */
  public Optional<Rest> rest(String workerId) {
    Instant now = clock.instant();
    return find(workerId)
        .filter(r -> r.until() != null && r.until().isAfter(now))
        .map(r -> new Rest(r.until(), r.restFailures(), r.lastFailure()));
  }

  /** Every worker that rests now, with the end of its rest. */
  public Map<String, Instant> restingNow() {
    Map<String, Instant> out = new HashMap<>();
    jdbc.sql("SELECT worker_id, rest_until FROM tray_worker_rest WHERE rest_until > ?")
        .param(ts(clock.instant()))
        .query((RowCallbackHandler) rs -> out.put(rs.getString("worker_id"), instant(rs, "rest_until")));
    return out;
  }

  public void forget(String workerId) {
    jdbc.sql("DELETE FROM tray_worker_rest WHERE worker_id = ?").param(workerId).update();
  }

  private record Row(int streak, int rests, Instant until, int restFailures, String lastFailure, Instant lastFailureAt) {}

  private Optional<Row> find(String workerId) {
    return jdbc.sql("""
            SELECT fail_streak, rests, rest_until, rest_failures, last_failure, last_failure_at
            FROM tray_worker_rest WHERE worker_id = ?""")
        .param(workerId)
        .query((rs, i) -> new Row(rs.getInt("fail_streak"), rs.getInt("rests"), instant(rs, "rest_until"),
            rs.getInt("rest_failures"), rs.getString("last_failure"), instant(rs, "last_failure_at")))
        .optional();
  }

  private static String cut(String s) {
    return s.length() <= 1024 ? s : s.substring(0, 1023) + "…";
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

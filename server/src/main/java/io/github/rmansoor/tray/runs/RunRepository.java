package io.github.rmansoor.tray.runs;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code tray_run} table: one row per worker and Carte object id. */
@Repository
public class RunRepository {

  public record RunRow(
      String workerId,
      String workerName,
      String carteId,
      String trayJobId,
      String kind,
      String name,
      RunState state,
      String status,
      String error,
      String errorCode,
      Instant startedAt,
      Instant endedAt,
      Instant firstSeenAt,
      Instant updatedAt,
      Instant sortAt) {}

  /** Where the previous page ended: runs sort by sortAt descending, then worker and Carte id ascending. */
  public record Position(Instant sortAt, String workerId, String carteId) {}

  /** Filters for {@link #page}; null means any. */
  public record Filter(String workerId, RunState state, String kind, Instant from, Instant to) {}

  private static final String COLUMNS = """
      r.worker_id, w.name AS worker_name, r.carte_id, r.tray_job_id, r.kind, r.name, r.state, r.status, r.error, r.error_code,
      r.started_at, r.ended_at, r.first_seen_at, r.updated_at, r.sort_at""";

  private final JdbcClient jdbc;

  public RunRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<RunRow> find(String workerId, String carteId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_run r LEFT JOIN tray_worker w ON w.worker_id = r.worker_id"
            + " WHERE r.worker_id = ? AND r.carte_id = ?")
        .params(workerId, carteId)
        .query(RunRepository::map)
        .optional();
  }

  /** Inserts the run, or updates it in place; a run already reported is never moved in the history order. */
  public void upsert(RunRow r) {
    int updated = jdbc.sql("""
            UPDATE tray_run SET tray_job_id = COALESCE(?, tray_job_id), kind = ?, name = ?, state = ?, status = ?,
              error = ?, error_code = ?, started_at = COALESCE(?, started_at), ended_at = ?, updated_at = ?
            WHERE worker_id = ? AND carte_id = ?""")
        .params(r.trayJobId(), r.kind(), r.name(), r.state().wire(), r.status(), r.error(), r.errorCode(), ts(r.startedAt()),
            ts(r.endedAt()), ts(r.updatedAt()), r.workerId(), r.carteId())
        .update();
    if (updated == 0) {
      jdbc.sql("""
              INSERT INTO tray_run (worker_id, carte_id, tray_job_id, kind, name, state, status, error, error_code, started_at,
                ended_at, first_seen_at, updated_at, sort_at)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
          .params(r.workerId(), r.carteId(), r.trayJobId(), r.kind(), r.name(), r.state().wire(), r.status(),
              r.error(), r.errorCode(), ts(r.startedAt()), ts(r.endedAt()), ts(r.firstSeenAt()), ts(r.updatedAt()), ts(r.sortAt()))
          .update();
    }
  }

  /** One page, newest first, starting after {@code after} (null: the first page). */
  public List<RunRow> page(Filter f, Position after, int limit) {
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    List<Object> params = new ArrayList<>();
    if (f.workerId() != null) {
      where.append(" AND r.worker_id = ?");
      params.add(f.workerId());
    }
    if (f.state() != null) {
      where.append(" AND r.state = ?");
      params.add(f.state().wire());
    }
    if (f.kind() != null) {
      where.append(" AND r.kind = ?");
      params.add(f.kind());
    }
    if (f.from() != null) {
      where.append(" AND r.sort_at >= ?");
      params.add(ts(f.from()));
    }
    if (f.to() != null) {
      where.append(" AND r.sort_at < ?");
      params.add(ts(f.to()));
    }
    if (after != null) {
      where.append(" AND (r.sort_at < ? OR (r.sort_at = ? AND (r.worker_id > ? OR (r.worker_id = ? AND r.carte_id > ?))))");
      params.add(ts(after.sortAt()));
      params.add(ts(after.sortAt()));
      params.add(after.workerId());
      params.add(after.workerId());
      params.add(after.carteId());
    }
    params.add(limit);
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_run r LEFT JOIN tray_worker w ON w.worker_id = r.worker_id"
            + where + " ORDER BY r.sort_at DESC, r.worker_id ASC, r.carte_id ASC LIMIT ?")
        .params(params)
        .query(RunRepository::map)
        .list();
  }

  public int countSince(Instant since) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_run WHERE sort_at >= ?").param(ts(since)).query(Integer.class).single();
  }

  public int countInStateSince(RunState state, Instant since) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_run WHERE state = ? AND sort_at >= ?")
        .params(state.wire(), ts(since))
        .query(Integer.class)
        .single();
  }

  public int countActive(String workerId) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_run WHERE worker_id = ? AND state IN ('running', 'paused')")
        .param(workerId)
        .query(Integer.class)
        .single();
  }

  /** Ends every run of the worker that hasn't ended, as lost. When it ended isn't known, so it gets no end time. */
  public int endLost(String workerId, LostReason reason, String why, Instant now) {
    return jdbc.sql("""
            UPDATE tray_run SET state = 'lost', error = ?, error_code = ?, updated_at = ?
            WHERE worker_id = ? AND state IN ('waiting', 'running', 'paused')""")
        .params(why, reason.wire(), ts(now), workerId)
        .update();
  }

  /**
   * Ends the unfinished runs of workers that have been OFFLINE or DEREGISTERED since before the cutoff. Their newest
   * event tells since when, not their last heartbeat: while Tray itself was off, workers only seemed silent.
   */
  public int endLostOfGoneWorkers(Instant cutoff, String why, Instant now) {
    return jdbc.sql("""
            UPDATE tray_run SET state = 'lost', error = ?, error_code = ?, updated_at = ?
            WHERE state IN ('waiting', 'running', 'paused') AND worker_id IN (
              SELECT w.worker_id FROM tray_worker w WHERE w.state IN ('OFFLINE', 'DEREGISTERED') AND NOT EXISTS (
                SELECT 1 FROM tray_worker_event e WHERE e.worker_id = w.worker_id AND e.event_at > ?))""")
        .params(why, LostReason.WORKER_GONE.wire(), ts(now), ts(cutoff))
        .update();
  }

  /** Retention: runs not updated since the cutoff. */
  public int deleteUpdatedBefore(Instant cutoff) {
    return jdbc.sql("DELETE FROM tray_run WHERE updated_at < ?").param(ts(cutoff)).update();
  }

  private static RunRow map(ResultSet rs, int row) throws SQLException {
    return new RunRow(
        rs.getString("worker_id"), rs.getString("worker_name"), rs.getString("carte_id"), rs.getString("tray_job_id"),
        rs.getString("kind"), rs.getString("name"), RunState.fromWire(rs.getString("state")), rs.getString("status"),
        rs.getString("error"), rs.getString("error_code"), instant(rs, "started_at"), instant(rs, "ended_at"), instant(rs, "first_seen_at"),
        instant(rs, "updated_at"), instant(rs, "sort_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

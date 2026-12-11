package io.github.rmansoor.tray.jobs;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code tray_job} table: the queue and every job's outcome. */
@Repository
public class JobRepository {

  /** One job as stored. Parameter, variable and label maps are JSON text. */
  public record JobRow(
      String jobId,
      long queueSeq,
      JobState state,
      String kind,
      String name,
      String sourceType,
      String sourcePath,
      String sourceRepository,
      String parametersJson,
      String variablesJson,
      String requiredLabelsJson,
      int priority,
      Integer timeoutSeconds,
      int maxAttempts,
      int attempts,
      Instant submittedAt,
      String submittedBy,
      String workerId,
      String carteId,
      Instant dispatchedAt,
      Instant startedAt,
      Instant endedAt,
      String placement,
      String error) {}

  private static final String COLUMNS = """
      job_id, queue_seq, state, kind, name, source_type, source_path, source_repository, parameters, variables,
      required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at, submitted_by, worker_id,
      carte_id, dispatched_at, started_at, ended_at, placement, error""";

  /** Dispatch order: higher priority first, then the order of submission. */
  static final String QUEUE_ORDER = "priority DESC, queue_seq ASC";

  private final JdbcClient jdbc;

  public JobRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(JobRow j) {
    jdbc.sql("""
            INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, source_repository, parameters,
              variables, required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at,
              submitted_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
        .params(j.jobId(), j.state().name(), j.kind(), j.name(), j.sourceType(), j.sourcePath(), j.sourceRepository(),
            j.parametersJson(), j.variablesJson(), j.requiredLabelsJson(), j.priority(), j.timeoutSeconds(),
            j.maxAttempts(), j.attempts(), ts(j.submittedAt()), j.submittedBy())
        .update();
  }

  public Optional<JobRow> find(String jobId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE job_id = ?").param(jobId).query(JobRepository::map).optional();
  }

  public Optional<JobRow> findForUpdate(String jobId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE job_id = ? FOR UPDATE")
        .param(jobId)
        .query(JobRepository::map)
        .optional();
  }

  /** Queued jobs in dispatch order. */
  public List<JobRow> findQueued(int limit) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE state = 'QUEUED' ORDER BY " + QUEUE_ORDER + " LIMIT ?")
        .param(limit)
        .query(JobRepository::map)
        .list();
  }

  /**
   * Jobs in the given states (all when empty): queued ones first in dispatch order, then the rest, newest
   * submission first.
   */
  public List<JobRow> list(Collection<JobState> states, int limit) {
    String where = states.isEmpty() ? "" : " WHERE state IN (" + String.join(",", states.stream().map(s -> "'" + s.name() + "'").toList()) + ")";
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job" + where + " " + """
             ORDER BY CASE WHEN state = 'QUEUED' THEN 0 ELSE 1 END,
              CASE WHEN state = 'QUEUED' THEN -priority ELSE 0 END,
              CASE WHEN state = 'QUEUED' THEN queue_seq ELSE -queue_seq END
             LIMIT ?""")
        .param(limit)
        .query(JobRepository::map)
        .list();
  }

  public int countInState(JobState state) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_job WHERE state = ?").param(state.name()).query(Integer.class).single();
  }

  /** Moves a job between states only if it is still in {@code from}; false when someone else moved it first. */
  public boolean compareAndSetState(String jobId, JobState from, JobState to, Instant endedAt, String error) {
    return jdbc.sql("""
            UPDATE tray_job SET state = ?, ended_at = COALESCE(?, ended_at), error = COALESCE(?, error)
            WHERE job_id = ? AND state = ?""")
        .params(to.name(), ts(endedAt), error, jobId, from.name())
        .update() == 1;
  }

  /** A job Tray handed to a worker that hasn't ended yet. */
  public record ActiveDispatch(String workerId, Instant dispatchedAt) {}

  public List<ActiveDispatch> findActiveDispatches() {
    return jdbc.sql("""
            SELECT worker_id, dispatched_at FROM tray_job
            WHERE state IN ('DISPATCHED', 'RUNNING') AND worker_id IS NOT NULL""")
        .query((rs, i) -> new ActiveDispatch(rs.getString("worker_id"), instant(rs, "dispatched_at")))
        .list();
  }

  /** When each worker last got a job from Tray. */
  public Map<String, Instant> findLastDispatchByWorker() {
    Map<String, Instant> last = new HashMap<>();
    jdbc.sql("""
            SELECT worker_id, MAX(dispatched_at) AS last_at FROM tray_job
            WHERE worker_id IS NOT NULL GROUP BY worker_id""")
        .query((RowCallbackHandler) rs -> last.put(rs.getString("worker_id"), instant(rs, "last_at")));
    return last;
  }

  private static JobRow map(ResultSet rs, int row) throws SQLException {
    int timeout = rs.getInt("timeout_seconds");
    Integer timeoutSeconds = rs.wasNull() ? null : timeout;
    return new JobRow(
        rs.getString("job_id"), rs.getLong("queue_seq"), JobState.valueOf(rs.getString("state")), rs.getString("kind"),
        rs.getString("name"), rs.getString("source_type"), rs.getString("source_path"),
        rs.getString("source_repository"), rs.getString("parameters"), rs.getString("variables"),
        rs.getString("required_labels"), rs.getInt("priority"), timeoutSeconds, rs.getInt("max_attempts"),
        rs.getInt("attempts"), instant(rs, "submitted_at"), rs.getString("submitted_by"), rs.getString("worker_id"),
        rs.getString("carte_id"), instant(rs, "dispatched_at"), instant(rs, "started_at"), instant(rs, "ended_at"),
        rs.getString("placement"), rs.getString("error"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

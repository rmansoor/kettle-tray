package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.runs.LostReason;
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
      String error,
      String errorCode,
      String sourceId,
      String pipelineKey,
      String preferredLabelsJson,
      String owner,
      String project,
      String waitingCode) {

    /** Whom the job counts for (CWDI-334): its owner, else its submitter. */
    public String ownerOrSubmitter() {
      return owner != null ? owner : submittedBy;
    }
  }

  private static final String COLUMNS = """
      job_id, queue_seq, state, kind, name, source_type, source_path, source_repository, parameters, variables,
      required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at, submitted_by, worker_id,
      carte_id, dispatched_at, started_at, ended_at, placement, error, error_code, source_id, pipeline_key,
      preferred_labels, owner_name, project_name, waiting_code""";

  /** Dispatch order without fair sharing: higher priority first, then the order of submission. */
  static final String QUEUE_ORDER = "priority DESC, queue_seq ASC";

  /**
   * Dispatch order with fair sharing (CWDI-334): higher priority first; within it, owners take turns. A job's turn is
   * the number of its owner's jobs running now plus those of its owner queued ahead of it at the same priority, so an
   * owner with 500 queued jobs doesn't hold up one with a single job, and an owner already running many waits.
   */
  static final String FAIR_QUEUE = """
      SELECT %s FROM (
        SELECT q.*, ROW_NUMBER() OVER (PARTITION BY q.priority, COALESCE(q.owner_name, q.submitted_by)
          ORDER BY q.queue_seq) - 1 + COALESCE(a.active, 0) AS fair_turn
        FROM tray_job q
        LEFT JOIN (SELECT COALESCE(owner_name, submitted_by) AS who, COUNT(*) AS active FROM tray_job
                   WHERE state IN ('DISPATCHED', 'RUNNING') GROUP BY COALESCE(owner_name, submitted_by)) a
          ON a.who = COALESCE(q.owner_name, q.submitted_by)
        WHERE q.state = 'QUEUED') f
      ORDER BY priority DESC, fair_turn ASC, queue_seq ASC LIMIT ?""";

  private final JdbcClient jdbc;
  private final FairnessProperties fairness;

  public JobRepository(JdbcClient jdbc, FairnessProperties fairness) {
    this.jdbc = jdbc;
    this.fairness = fairness == null ? FairnessProperties.defaults() : fairness;
  }

  public void insert(JobRow j) {
    jdbc.sql("""
            INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, source_repository, parameters,
              variables, required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at,
              submitted_by, preferred_labels, owner_name, project_name)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
        .params(j.jobId(), j.state().name(), j.kind(), j.name(), j.sourceType(), j.sourcePath(), j.sourceRepository(),
            j.parametersJson(), j.variablesJson(), j.requiredLabelsJson(), j.priority(), j.timeoutSeconds(),
            j.maxAttempts(), j.attempts(), ts(j.submittedAt()), j.submittedBy(), j.preferredLabelsJson(), j.owner(),
            j.project())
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
  /** Queued jobs in dispatch order: fair between owners unless tray.fairness.fair-order is off (CWDI-334). */
  public List<JobRow> findQueued(int limit) {
    String sql = fairness.fairOrder()
        ? FAIR_QUEUE.formatted(COLUMNS)
        : "SELECT " + COLUMNS + " FROM tray_job WHERE state = 'QUEUED' ORDER BY " + QUEUE_ORDER + " LIMIT ?";
    return jdbc.sql(sql).param(limit).query(JobRepository::map).list();
  }

  /** Jobs of this owner (or, without one, submitter) that are dispatched or running (CWDI-334). */
  public int countActiveOfOwner(String ownerOrSubmitter) {
    return jdbc.sql("""
            SELECT COUNT(*) FROM tray_job WHERE state IN ('DISPATCHED', 'RUNNING')
              AND COALESCE(owner_name, submitted_by) = ?""")
        .param(ownerOrSubmitter).query(Integer.class).single();
  }

  /** Jobs of this project that are dispatched or running (CWDI-334). */
  public int countActiveOfProject(String project) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_job WHERE state IN ('DISPATCHED', 'RUNNING') AND project_name = ?")
        .param(project).query(Integer.class).single();
  }

  /**
   * Jobs in the given states (all when empty): queued ones first in dispatch order, then the rest, newest
   * submission first.
   */
  public List<JobRow> list(Collection<JobState> states, int limit) {
    if (fairness.fairOrder() && (states.isEmpty() || states.contains(JobState.QUEUED))) {
      // Queued jobs in the order they will go (CWDI-334), then the others as below.
      List<JobRow> out = new java.util.ArrayList<>(findQueued(limit));
      List<JobState> others = (states.isEmpty() ? List.of(JobState.values()) : List.copyOf(states)).stream()
          .filter(s -> s != JobState.QUEUED).toList();
      if (out.size() < limit && !others.isEmpty()) {
        out.addAll(jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE state IN ("
                + String.join(",", others.stream().map(s -> "'" + s.name() + "'").toList())
                + ") ORDER BY queue_seq DESC LIMIT ?")
            .param(limit - out.size()).query(JobRepository::map).list());
      }
      return out;
    }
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
            UPDATE tray_job SET state = ?, ended_at = COALESCE(?, ended_at), error = COALESCE(?, error), error_code = NULL
            WHERE job_id = ? AND state = ?""")
        .params(to.name(), ts(endedAt), error, jobId, from.name())
        .update() == 1;
  }

  // ---- Dispatch (CWDI-189). Each change is one conditional UPDATE, so two writers can't both move a job.

  /** Takes a queued job for a worker; false if it is no longer queued (cancelled, or taken by another Tray). */
  public boolean claim(String jobId, String workerId, Instant at, String placement) {
    return claim(jobId, workerId, at, placement, null);
  }

  /** @param expectedHeapBytes the memory the job is expected to need (CWDI-333), null when unknown */
  public boolean claim(String jobId, String workerId, Instant at, String placement, Long expectedHeapBytes) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'DISPATCHED', worker_id = ?, carte_id = NULL, dispatched_at = ?,
              started_at = NULL, ended_at = NULL, attempts = attempts + 1, placement = ?, error = NULL, error_code = NULL,
              expected_heap_bytes = ?, waiting_code = NULL
            WHERE job_id = ? AND state = 'QUEUED'""")
        .params(workerId, ts(at), placement, expectedHeapBytes, jobId)
        .update() == 1;
  }

  /** Records the Carte id the worker answered with, unless the heartbeat already set it. */
  public void setCarteId(String jobId, String workerId, String carteId) {
    jdbc.sql("UPDATE tray_job SET carte_id = ? WHERE job_id = ? AND worker_id = ? AND carte_id IS NULL")
        .params(carteId, jobId, workerId)
        .update();
  }

  /**
   * The worker didn't start the job: back to the queue, never to that worker again. The refusal doesn't count as an
   * attempt.
   */
  public boolean requeue(String jobId, String workerId, String excludedJson, String error) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'QUEUED', worker_id = NULL, carte_id = NULL, dispatched_at = NULL,
              attempts = attempts - 1, excluded_workers = ?, error = ?, error_code = NULL
            WHERE job_id = ? AND state = 'DISPATCHED' AND worker_id = ? AND carte_id IS NULL""")
        .params(excludedJson, error, jobId, workerId)
        .update() == 1;
  }

  /** Ends a job that is still {@code from}. */
  public boolean finish(String jobId, JobState from, JobState to, Instant endedAt, String error) {
    return jdbc.sql("UPDATE tray_job SET state = ?, ended_at = ?, error = ?, error_code = NULL WHERE job_id = ? AND state = ?")
        .params(to.name(), ts(endedAt), error, jobId, from.name())
        .update() == 1;
  }

  /** A dispatched job the worker reports running: RUNNING, with its Carte id and start time. */
  public boolean markRunning(String jobId, String workerId, String carteId, Instant startedAt) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'RUNNING', carte_id = ?, started_at = ?
            WHERE job_id = ? AND state = 'DISPATCHED' AND worker_id = ? AND (carte_id IS NULL OR carte_id = ?)""")
        .params(carteId, ts(startedAt), jobId, workerId, carteId)
        .update() == 1;
  }

  /** A dispatched or running job the worker reports ended. */
  public boolean markEnded(String jobId, String workerId, String carteId, JobState to, Instant startedAt,
      Instant endedAt, String error) {
    return jdbc.sql("""
            UPDATE tray_job SET state = ?, carte_id = ?, started_at = COALESCE(started_at, ?), ended_at = ?, error = ?,
              error_code = NULL
            WHERE job_id = ? AND state IN ('DISPATCHED', 'RUNNING') AND worker_id = ?
              AND (carte_id IS NULL OR carte_id = ?)""")
        .params(to.name(), carteId, ts(startedAt), ts(endedAt), error, jobId, workerId, carteId)
        .update() == 1;
  }

  /**
   * Why a queued job is still waiting (CWDI-328): the code anyone may see, and the words with details for
   * administrators. Written only when either changes.
   */
  public void setWaitingReason(String jobId, WaitReason code, String reason) {
    String wire = code == null ? null : code.wire();
    jdbc.sql("""
            UPDATE tray_job SET placement = ?, waiting_code = ?
            WHERE job_id = ? AND state = 'QUEUED'
              AND (placement IS DISTINCT FROM ? OR waiting_code IS DISTINCT FROM ?)""")
        .params(reason, wire, jobId, reason, wire)
        .update();
  }

  /** When a worker last refused the job, or null. */
  public Instant findLastRefusal(String jobId) {
    return jdbc.sql("""
            SELECT MAX(ended_at) AS last_at FROM tray_job_attempt WHERE job_id = ? AND outcome = 'REFUSED'""")
        .param(jobId)
        .query((rs, i) -> instant(rs, "last_at"))
        .optional().orElse(null);
  }

  /** Every worker may be asked again (CWDI-328): after a pause, a refusal no longer keeps a worker from the job. */
  public void clearExcludedWorkers(String jobId) {
    jdbc.sql("UPDATE tray_job SET excluded_workers = NULL WHERE job_id = ? AND state = 'QUEUED'").param(jobId).update();
  }

  public String findExcludedWorkers(String jobId) {
    return jdbc.sql("SELECT excluded_workers FROM tray_job WHERE job_id = ?").param(jobId).query(String.class)
        .optional().orElse(null);
  }

  // ---- Failures and retries (CWDI-190).

  /** How one dispatch of a job ended. */
  public record AttemptRow(int attempt, boolean counted, String workerId, String carteId, Instant dispatchedAt,
      Instant startedAt, Instant endedAt, String outcome, String error, String errorCode) {}

  /**
   * Records the job's current dispatch (its worker, Carte id and times as the row holds them now) as one attempt.
   * Call it while the row still names the worker: after a final state, before a requeue.
   */
  public void recordAttempt(String jobId, String outcome, boolean counted, Instant endedAt, String error) {
    recordAttempt(jobId, outcome, counted, endedAt, error, null);
  }

  /** @param why set when Tray gave the attempt up; null for every other outcome */
  public void recordAttempt(String jobId, String outcome, boolean counted, Instant endedAt, String error,
      LostReason why) {
    jdbc.sql("""
            INSERT INTO tray_job_attempt (job_id, attempt, counted, worker_id, carte_id, dispatched_at, started_at,
              ended_at, outcome, error, error_code)
            SELECT job_id, attempts, ?, worker_id, carte_id, dispatched_at, started_at, ?, ?, ?, CAST(? AS VARCHAR(32))
            FROM tray_job WHERE job_id = ? AND worker_id IS NOT NULL""")
        .params(counted, ts(endedAt), outcome, error, code(why), jobId)
        .update();
  }

  public List<AttemptRow> findAttempts(String jobId) {
    return jdbc.sql("""
            SELECT attempt, counted, worker_id, carte_id, dispatched_at, started_at, ended_at, outcome, error, error_code
            FROM tray_job_attempt WHERE job_id = ? ORDER BY id""")
        .param(jobId)
        .query((rs, i) -> new AttemptRow(rs.getInt("attempt"), rs.getBoolean("counted"), rs.getString("worker_id"),
            rs.getString("carte_id"), instant(rs, "dispatched_at"), instant(rs, "started_at"),
            instant(rs, "ended_at"), rs.getString("outcome"), rs.getString("error"),
            rs.getString("error_code")))
        .list();
  }

  public void setCarteName(String jobId, String carteName) {
    jdbc.sql("UPDATE tray_job SET carte_name = ? WHERE job_id = ? AND carte_name IS NULL")
        .params(carteName, jobId)
        .update();
  }

  public String findCarteName(String jobId) {
    return jdbc.sql("SELECT carte_name FROM tray_job WHERE job_id = ?").param(jobId).query(String.class)
        .optional().orElse(null);
  }

  /** Jobs a worker holds now: dispatched or running. */
  public List<JobRow> findActive() {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE state IN ('DISPATCHED', 'RUNNING') ORDER BY queue_seq")
        .query(JobRepository::map)
        .list();
  }

  public List<JobRow> findRunningForUpdate(String workerId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE state = 'RUNNING' AND worker_id = ? ORDER BY queue_seq FOR UPDATE")
        .param(workerId)
        .query(JobRepository::map)
        .list();
  }

  /** A lost job with attempts left: back in the queue, keeping its attempt count. */
  public boolean requeueLost(String jobId, JobState from, String workerId, String error, LostReason why) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'QUEUED', worker_id = NULL, carte_id = NULL, carte_name = NULL,
              dispatched_at = NULL, started_at = NULL, ended_at = NULL, error = ?, error_code = ?
            WHERE job_id = ? AND state = ? AND worker_id = ?""")
        .params(error, code(why), jobId, from.name(), workerId)
        .update() == 1;
  }

  /** Ends a job its worker holds (lost, timed out, cancelled), if it is still {@code from} on that worker. */
  public boolean endActive(String jobId, JobState from, String workerId, JobState to, Instant endedAt, String error) {
    return endActive(jobId, from, workerId, to, endedAt, error, null);
  }

  public boolean endActive(String jobId, JobState from, String workerId, JobState to, Instant endedAt, String error,
      LostReason why) {
    return jdbc.sql("""
            UPDATE tray_job SET state = ?, ended_at = ?, error = ?, error_code = ?
            WHERE job_id = ? AND state = ? AND worker_id = ?""")
        .params(to.name(), ts(endedAt), error, code(why), jobId, from.name(), workerId)
        .update() == 1;
  }

  /** A job Tray handed to a worker that hasn't ended yet; {@code reported} once the worker has reported its run. */
  public record ActiveDispatch(String workerId, Instant dispatchedAt, boolean reported, Long expectedHeapBytes) {

    public ActiveDispatch(String workerId, Instant dispatchedAt, boolean reported) {
      this(workerId, dispatchedAt, reported, null);
    }
  }

  public List<ActiveDispatch> findActiveDispatches() {
    return jdbc.sql("""
            SELECT worker_id, dispatched_at, state, expected_heap_bytes FROM tray_job
            WHERE state IN ('DISPATCHED', 'RUNNING') AND worker_id IS NOT NULL""")
        .query((rs, i) -> {
          long heap = rs.getLong("expected_heap_bytes");
          Long expected = rs.wasNull() ? null : heap;
          return new ActiveDispatch(rs.getString("worker_id"), instant(rs, "dispatched_at"),
              !"DISPATCHED".equals(rs.getString("state")), expected);
        })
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
        rs.getString("placement"), rs.getString("error"), rs.getString("error_code"), rs.getString("source_id"),
        rs.getString("pipeline_key"), rs.getString("preferred_labels"), rs.getString("owner_name"),
        rs.getString("project_name"), rs.getString("waiting_code"));
  }

  private static String code(LostReason why) {
    return why == null ? null : why.wire();
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

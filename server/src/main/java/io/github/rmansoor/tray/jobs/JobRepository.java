package io.github.rmansoor.tray.jobs;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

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
      String waitingCode,
      int dispatches,
      ServerPart server,
      boolean preview,
      String pluginsJson,
      String missingPluginsJson,
      boolean longRun) {

    /** Whom the job counts for (CWDI-334): its owner, else its submitter. */
    public String ownerOrSubmitter() {
      return owner != null ? owner : submittedBy;
    }
  }

  /** What only a job of the Pentaho Server has; null for every other. The last two are for lists and audit only. */
  public record ServerPart(String runId, String kettle, boolean needsAllSteps, String requestedBy, String origin) {}

  /**
   * Sets error and error_code from a {@link Why}. The sentence of a server run is never stored, only its code; this is
   * the one place that decides it, whoever calls.
   */
  private static final String SET_WHY = """
      error = CASE WHEN source_type = 'server' THEN NULL ELSE CAST(? AS TEXT) END,
      error_code = CASE WHEN source_type = 'server' THEN CAST(? AS VARCHAR(32)) ELSE CAST(? AS VARCHAR(32)) END""";

  private static final String COLUMNS = """
      job_id, queue_seq, state, kind, name, source_type, source_path, source_repository, parameters, variables,
      required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at, submitted_by, worker_id,
      carte_id, dispatched_at, started_at, ended_at, placement, error, error_code, source_id, pipeline_key,
      preferred_labels, owner_name, project_name, waiting_code, dispatches, run_id, source_kettle, needs_all_steps,
      requested_by, origin, preview, plugins, missing_plugins, long_run""";

  /** Previews first (CWDI-329): they are short, and someone waits for them. */
  static final String PREVIEWS_FIRST = "COALESCE(preview, FALSE) DESC";

  /** Dispatch order without fair sharing: previews, then higher priority first, then the order of submission. */
  static final String QUEUE_ORDER = PREVIEWS_FIRST + ", priority DESC, queue_seq ASC";

  /** A job in one of these has ended for good. One that is lost with attempts left goes back to QUEUED instead. */
  static final Set<JobState> ENDED = EnumSet.of(JobState.FINISHED, JobState.FAILED, JobState.CANCELLED, JobState.LOST);
  private static final String IS_ENDED = "state IN ('FINISHED', 'FAILED', 'CANCELLED', 'LOST')";
  /** A map that still has a value. Names can't hold a colon or a quote, and a removed value is JSON null. */
  private static final String HAS_VALUES = "(parameters LIKE '%:\"%' OR variables LIKE '%:\"%')";
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};
  /** Jobs changed in one step when ended jobs are cleaned up. */
  static final int BATCH = 500;

  /**
   * Dispatch order with fair sharing (CWDI-334): previews first (CWDI-329), then higher priority; within it, owners take turns. A job's turn is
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
      ORDER BY COALESCE(preview, FALSE) DESC, priority DESC, fair_turn ASC, queue_seq ASC LIMIT ?""";

  private final JdbcClient jdbc;
  private final JdbcTemplate template;
  private final JsonMapper json;
  private final FairnessProperties fairness;

  public JobRepository(JdbcClient jdbc, JdbcTemplate template, JsonMapper json, FairnessProperties fairness) {
    this.jdbc = jdbc;
    this.template = template;
    this.json = json;
    this.fairness = fairness == null ? FairnessProperties.defaults() : fairness;
  }

  public void insert(JobRow j) {
    ServerPart sp = j.server();
    jdbc.sql("""
            INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, source_repository, parameters,
              variables, required_labels, priority, timeout_seconds, max_attempts, attempts, submitted_at,
              submitted_by, preferred_labels, owner_name, project_name, run_id, source_kettle, needs_all_steps,
              requested_by, origin, preview, plugins)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
        .params(j.jobId(), j.state().name(), j.kind(), j.name(), j.sourceType(), j.sourcePath(), j.sourceRepository(),
            j.parametersJson(), j.variablesJson(), j.requiredLabelsJson(), j.priority(), j.timeoutSeconds(),
            j.maxAttempts(), j.attempts(), ts(j.submittedAt()), j.submittedBy(), j.preferredLabelsJson(), j.owner(),
            j.project(), sp == null ? null : sp.runId(), sp == null ? null : sp.kettle(),
            sp == null ? null : sp.needsAllSteps(), sp == null ? null : sp.requestedBy(), sp == null ? null : sp.origin(),
            j.preview() ? Boolean.TRUE : null, j.pluginsJson())
        .update();
  }

  public Optional<JobRow> find(String jobId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE job_id = ?").param(jobId).query(JobRepository::map).optional();
  }

  /** A run id is unique per submitter only. */
  public Optional<JobRow> findByRunId(String submittedBy, String runId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE submitted_by = ? AND run_id = ?")
        .params(submittedBy, runId)
        .query(JobRepository::map)
        .optional();
  }

  /** The fingerprint of the keys its worker had when the job was sent to it. */
  public String findRunKeysFingerprint(String jobId) {
    return jdbc.sql("SELECT run_keys_fingerprint FROM tray_job WHERE job_id = ?").param(jobId).query(String.class)
        .optional().orElse(null);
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
  public boolean compareAndSetState(String jobId, JobState from, JobState to, Instant endedAt, Why why) {
    boolean moved = jdbc.sql("UPDATE tray_job SET state = ?, ended_at = COALESCE(?, ended_at), " + SET_WHY
            + " WHERE job_id = ? AND state = ?")
        .params(to.name(), ts(endedAt), why.text(), why.code(), why.codeOfOtherJobs(), jobId, from.name())
        .update() == 1;
    return dropValuesIfEnded(moved, jobId, to);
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
              started_at = NULL, ended_at = NULL, attempts = attempts + 1, dispatches = dispatches + 1,
              run_keys_fingerprint = (SELECT w.run_keys_fingerprint FROM tray_worker w WHERE w.worker_id = ?),
              placement = ?, error = NULL, error_code = NULL, expected_heap_bytes = ?, waiting_code = NULL, missing_plugins = NULL
            WHERE job_id = ? AND state = 'QUEUED'""")
        .params(workerId, ts(at), workerId, placement, expectedHeapBytes, jobId)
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
  public boolean requeue(String jobId, String workerId, String excludedJson, Why why) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'QUEUED', worker_id = NULL, carte_id = NULL, dispatched_at = NULL,
              attempts = attempts - 1, excluded_workers = ?, """ + " " + SET_WHY + " " + """
            WHERE job_id = ? AND state = 'DISPATCHED' AND worker_id = ? AND carte_id IS NULL""")
        .params(excludedJson, why.text(), why.code(), why.codeOfOtherJobs(), jobId, workerId)
        .update() == 1;
  }

  /** Ends a job that is still {@code from}. */
  public boolean finish(String jobId, JobState from, JobState to, Instant endedAt, Why why) {
    boolean moved = jdbc.sql("UPDATE tray_job SET state = ?, ended_at = ?, " + SET_WHY + " WHERE job_id = ? AND state = ?")
        .params(to.name(), ts(endedAt), why.text(), why.code(), why.codeOfOtherJobs(), jobId, from.name())
        .update() == 1;
    return dropValuesIfEnded(moved, jobId, to);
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
      Instant endedAt, Why why) {
    boolean moved = jdbc.sql("""
            UPDATE tray_job SET state = ?, carte_id = ?, started_at = COALESCE(started_at, ?), ended_at = ?,
            """ + SET_WHY + " " + """
            WHERE job_id = ? AND state IN ('DISPATCHED', 'RUNNING') AND worker_id = ?
              AND (carte_id IS NULL OR carte_id = ?)""")
        .params(to.name(), carteId, ts(startedAt), ts(endedAt), why.text(), why.code(), why.codeOfOtherJobs(), jobId, workerId,
            carteId)
        .update() == 1;
    return dropValuesIfEnded(moved, jobId, to);
  }

  /**
   * Why a queued job is still waiting (CWDI-328): the code anyone may see, and the words with details for
   * administrators. Written only when either changes.
   */
  public void setWaitingReason(String jobId, WaitReason code, String reason) {
    setWaitingReason(jobId, code, reason, null);
  }

  /** @param missingPlugins the plugins no worker has, while it waits for them (CWDI-365); else null */
  public void setWaitingReason(String jobId, WaitReason code, String reason, List<String> missingPlugins) {
    String wire = code == null ? null : code.wire();
    String missing = missingPlugins == null || missingPlugins.isEmpty() ? null : json.writeValueAsString(missingPlugins);
    jdbc.sql("""
            UPDATE tray_job SET placement = ?, waiting_code = ?, missing_plugins = ?
            WHERE job_id = ? AND state = 'QUEUED'
              AND (placement IS DISTINCT FROM ? OR waiting_code IS DISTINCT FROM ? OR missing_plugins IS DISTINCT FROM ?)""")
        .params(reason, wire, missing, jobId, reason, wire, missing)
        .update();
  }

  /**
   * A failed job's missing plugins (CWBA-817): the connector types its worker took back. Shown like those a job
   * waited for, so the reader can name them.
   */
  public void setFailedMissing(String jobId, List<String> missing) {
    jdbc.sql("UPDATE tray_job SET missing_plugins = ? WHERE job_id = ? AND state = 'FAILED'")
        .params(missing.isEmpty() ? null : json.writeValueAsString(missing), jobId)
        .update();
  }

  /** Queued jobs that wait because no worker has the plugins they need (CWDI-365) and have a time limit. */
  public List<JobRow> findWaitingForPlugins() {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE state = 'QUEUED' AND waiting_code = ? "
            + "AND timeout_seconds IS NOT NULL")
        .param(WaitReason.MISSING_PLUGINS.wire()).query(JobRepository::map).list();
  }

  /** Workers that couldn't reach the server for a job, and since when none of them could. */
  public record Unreachable(String pausedWorkersJson, Instant since) {}

  public Unreachable findUnreachable(String jobId) {
    return jdbc.sql("SELECT paused_workers, server_unreachable_since FROM tray_job WHERE job_id = ?").param(jobId)
        .query((rs, i) -> new Unreachable(rs.getString(1), instant(rs, "server_unreachable_since")))
        .optional().orElse(new Unreachable(null, null));
  }

  /** Nulls once a worker reached the server. */
  public void setUnreachable(String jobId, String pausedWorkersJson, Instant since) {
    jdbc.sql("UPDATE tray_job SET paused_workers = ?, server_unreachable_since = ? WHERE job_id = ?")
        .params(pausedWorkersJson, ts(since), jobId).update();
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
  public record AttemptRow(int attempt, Integer dispatch, boolean counted, String workerId, String carteId, Instant dispatchedAt,
      Instant startedAt, Instant endedAt, String outcome, String error, String errorCode) {}

  /**
   * Records the job's current dispatch (its worker, Carte id and times as the row holds them now) as one attempt.
   * Call it while the row still names the worker: after a final state, before a requeue.
   */
  public void recordAttempt(String jobId, String outcome, boolean counted, Instant endedAt, Why why) {
    jdbc.sql("""
            INSERT INTO tray_job_attempt (job_id, attempt, dispatch, counted, worker_id, carte_id, dispatched_at,
              started_at, ended_at, outcome, error, error_code)
            SELECT job_id, attempts, dispatches, ?, worker_id, carte_id, dispatched_at, started_at, ?, ?,
              CASE WHEN source_type = 'server' THEN NULL ELSE CAST(? AS TEXT) END,
              CASE WHEN source_type = 'server' THEN CAST(? AS VARCHAR(32)) ELSE CAST(? AS VARCHAR(32)) END
            FROM tray_job WHERE job_id = ? AND worker_id IS NOT NULL""")
        .params(counted, ts(endedAt), outcome, why.text(), why.code(), why.codeOfOtherJobs(), jobId)
        .update();
  }

  // ---- A worker that comes back with a run Tray gave up on (CWDI-434).

  /** A lost attempt whose run may still be going: not one whose worker process restarted (its runs died with it). */
  private static final String MAY_STILL_RUN = "(error_code IS NULL OR error_code <> '" + io.github.rmansoor.tray.runs.LostReason.WORKER_RESTARTED.wire() + "')";

  /** An attempt Tray recorded as lost, with the row id to note it by. */
  public record LostAttempt(long id, int attempt, Integer dispatch, Instant dispatchedAt, Instant startedAt) {}

  /**
   * The latest attempt of the job that Tray recorded as LOST on this worker, for this Carte run (or for a run whose
   * Carte id Tray never learnt). Empty when there is none.
   */
  public Optional<LostAttempt> findLostAttempt(String jobId, String workerId, String carteId) {
    return jdbc.sql("""
            SELECT id, attempt, dispatch, dispatched_at, started_at FROM tray_job_attempt
            WHERE job_id = ? AND worker_id = ? AND outcome = 'LOST' AND (carte_id IS NULL OR carte_id = ?)
              AND """ + MAY_STILL_RUN + """
            ORDER BY id DESC FETCH FIRST 1 ROWS ONLY""")
        .params(jobId, workerId, carteId)
        .query((rs, n) -> new LostAttempt(rs.getLong("id"), rs.getInt("attempt"), (Integer) rs.getObject("dispatch"),
            instant(rs, "dispatched_at"), instant(rs, "started_at")))
        .optional();
  }

  /**
   * Gives a queued job back to the run of a lost attempt that turned out to be still going: the job is that attempt
   * again, on its worker and Carte run. Only while nothing has been dispatched since, so the attempt is still the
   * job's latest. False if the job is no longer queued or was sent again meanwhile.
   */
  public boolean resumeLostAttempt(String jobId, String workerId, String carteId, LostAttempt lost) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'DISPATCHED', worker_id = ?, carte_id = ?, dispatched_at = ?, started_at = ?,
              ended_at = NULL, error = NULL, error_code = NULL, waiting_code = NULL, missing_plugins = NULL
            WHERE job_id = ? AND state = 'QUEUED' AND attempts = ?
              AND NOT EXISTS (SELECT 1 FROM tray_job_attempt a WHERE a.job_id = ? AND a.id > ?)""")
        .params(workerId, carteId, ts(lost.dispatchedAt()), ts(lost.startedAt()), jobId, lost.attempt(), jobId, lost.id())
        .update() == 1;
  }

  /**
   * Adds what Tray learnt later to a lost attempt's record, once, and makes it not count toward the job's attempts
   * when it {@code uncount}s. A server run's attempt keeps its text empty, as everywhere.
   */
  public void noteLostAttempt(long attemptId, String note, boolean uncount) {
    jdbc.sql("""
            UPDATE tray_job_attempt SET
              error = CASE WHEN (SELECT j.source_type FROM tray_job j WHERE j.job_id = tray_job_attempt.job_id) = 'server'
                THEN error ELSE CONCAT(COALESCE(error, ''), CAST(? AS TEXT)) END,
              counted = CASE WHEN ? THEN FALSE ELSE counted END
            WHERE id = ? AND (error IS NULL OR POSITION(CAST(? AS TEXT) IN error) = 0)""")
        .params(note, uncount, attemptId, note)
        .update();
  }

  /**
   * True while the job waits for a worker that came back (CWDI-434): its latest attempt was lost on a worker that has
   * registered again since and hasn't sent its first heartbeat yet. That heartbeat reports every run the worker holds,
   * so Tray learns whether the lost attempt is still going before it sends the job anywhere.
   */
  public boolean waitsForReturningWorker(String jobId) {
    return jdbc.sql("""
            SELECT COUNT(*) FROM tray_job_attempt a JOIN tray_worker w ON w.worker_id = a.worker_id
            WHERE a.id = (SELECT MAX(b.id) FROM tray_job_attempt b WHERE b.job_id = ?)
              AND a.outcome = 'LOST' AND """ + MAY_STILL_RUN.replace("error_code", "a.error_code") + """
              AND w.state IN ('ONLINE', 'DRAINING') AND w.last_seq < 0
              AND w.registered_at >= a.ended_at""")
        .param(jobId)
        .query(Integer.class).single() > 0;
  }

  public List<AttemptRow> findAttempts(String jobId) {
    return jdbc.sql("""
            SELECT attempt, dispatch, counted, worker_id, carte_id, dispatched_at, started_at, ended_at, outcome, error, error_code
            FROM tray_job_attempt WHERE job_id = ? ORDER BY id""")
        .param(jobId)
        .query((rs, i) -> new AttemptRow(rs.getInt("attempt"), rs.getObject("dispatch", Integer.class), rs.getBoolean("counted"), rs.getString("worker_id"),
            rs.getString("carte_id"), instant(rs, "dispatched_at"), instant(rs, "started_at"),
            instant(rs, "ended_at"), rs.getString("outcome"), rs.getString("error"),
            rs.getString("error_code")))
        .list();
  }

  /** Tags the job as a long run (CWDI-652). */
  public void setLongRun(String jobId) {
    jdbc.sql("UPDATE tray_job SET long_run = TRUE WHERE job_id = ?").param(jobId).update();
  }

  /** The job's own memory limit in MB (CWDI-444); null keeps Tray's default. */
  public void setMemoryLimit(String jobId, Integer memoryLimitMb) {
    jdbc.sql("UPDATE tray_job SET memory_limit_mb = ? WHERE job_id = ?").params(memoryLimitMb, jobId).update();
  }

  /** The job's own memory limit in MB, if it named one (CWDI-444). */
  public Optional<Integer> memoryLimitMb(String jobId) {
    return jdbc.sql("SELECT memory_limit_mb FROM tray_job WHERE job_id = ?").param(jobId)
        .query((rs, n) -> {
          int v = rs.getInt(1);
          return rs.wasNull() ? null : v;
        }).optional();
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

  /** The worker's runs of the Pentaho Server dispatched or running, oldest first, at most {@code limit} (CWDI-384). */
  public List<JobRow> serverRunsGoingOn(String workerId, int limit) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_job WHERE source_type = 'server' AND state IN ('DISPATCHED', 'RUNNING')"
            + " AND worker_id = ? ORDER BY queue_seq LIMIT ?")
        .param(workerId)
        .param(limit)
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
  public boolean requeueLost(String jobId, JobState from, String workerId, Why why) {
    return jdbc.sql("""
            UPDATE tray_job SET state = 'QUEUED', worker_id = NULL, carte_id = NULL, carte_name = NULL,
              dispatched_at = NULL, started_at = NULL, ended_at = NULL,
            """ + SET_WHY + " " + """
            WHERE job_id = ? AND state = ? AND worker_id = ?""")
        .params(why.text(), why.code(), why.codeOfOtherJobs(), jobId, from.name(), workerId)
        .update() == 1;
  }

  /** Ends a job its worker holds (lost, timed out, cancelled), if it is still {@code from} on that worker. */
  public boolean endActive(String jobId, JobState from, String workerId, JobState to, Instant endedAt, Why why) {
    boolean moved = jdbc.sql("UPDATE tray_job SET state = ?, ended_at = ?, " + SET_WHY
            + " WHERE job_id = ? AND state = ? AND worker_id = ?")
        .params(to.name(), ts(endedAt), why.text(), why.code(), why.codeOfOtherJobs(), jobId, from.name(), workerId)
        .update() == 1;
    return dropValuesIfEnded(moved, jobId, to);
  }

  // ---- What is kept of ended jobs.

  private boolean dropValuesIfEnded(boolean moved, String jobId, JobState to) {
    if (moved && ENDED.contains(to)) {
      jdbc.sql("SELECT job_id, parameters, variables FROM tray_job WHERE job_id = ?").param(jobId)
          .query(JobRepository::values).optional().ifPresent(v -> dropValues(List.of(v)));
    }
    return moved;
  }

  private record Values(String jobId, String parameters, String variables) {}

  private static Values values(ResultSet rs, int row) throws SQLException {
    return new Values(rs.getString("job_id"), rs.getString("parameters"), rs.getString("variables"));
  }

  /** Nothing needs the values of an ended job. Their names stay, because the API lists them. */
  private void dropValues(List<Values> jobs) {
    template.batchUpdate("UPDATE tray_job SET parameters = ?, variables = ? WHERE job_id = ? AND " + IS_ENDED, jobs, BATCH,
        (ps, v) -> {
          ps.setString(1, namesOnly(v.parameters()));
          ps.setString(2, namesOnly(v.variables()));
          ps.setString(3, v.jobId());
        });
  }

  private String namesOnly(String map) {
    Map<String, String> out = new TreeMap<>(json.readValue(map, MAP));
    out.replaceAll((name, value) -> null);
    return json.writeValueAsString(out);
  }

  /**
   * Drops the values of up to {@link #BATCH} ended jobs that still have them: those that ended under an older Tray, or
   * just before Tray stopped. Returns the last job id it changed, to go on from, or null when none are left.
   */
  public String dropLeftValues(String afterJobId) {
    List<Values> jobs = jdbc.sql("SELECT job_id, parameters, variables FROM tray_job WHERE job_id > ? AND " + IS_ENDED
            + " AND " + HAS_VALUES + " ORDER BY job_id LIMIT ?")
        .params(afterJobId, BATCH)
        .query(JobRepository::values)
        .list();
    if (jobs.isEmpty()) {
      return null;
    }
    dropValues(jobs);
    return jobs.get(jobs.size() - 1).jobId();
  }

  /** Deletes up to {@link #BATCH} jobs that ended before {@code cutoff}, with their attempts; returns how many. */
  public int deleteEndedBefore(Instant cutoff) {
    List<String> ids = jdbc.sql("SELECT job_id FROM tray_job WHERE " + IS_ENDED
            + " AND COALESCE(ended_at, submitted_at) < ? ORDER BY queue_seq LIMIT ?")
        .params(ts(cutoff), BATCH)
        .query(String.class)
        .list();
    for (String table : new String[] {"tray_job_attempt", "tray_job"}) {
      template.batchUpdate("DELETE FROM " + table + " WHERE job_id = ?", ids, BATCH, (ps, id) -> ps.setString(1, id));
    }
    return ids.size();
  }

  /**
   * Whether a reported run belongs to the Pentaho Server: by the job it names, or the one it named before (a report can
   * leave it out).
   */
  public boolean isServerRun(String workerId, String carteId, String trayJobId) {
    return jdbc.sql("""
            SELECT COUNT(*) FROM tray_job WHERE source_type = 'server' AND (job_id = CAST(? AS VARCHAR(36))
              OR job_id = (SELECT tray_job_id FROM tray_run WHERE worker_id = ? AND carte_id = ?)
              OR (worker_id = ? AND carte_id = ?))""")
        .params(trayJobId, workerId, carteId, workerId, carteId)
        .query(Integer.class).single() > 0;
  }

  /** A job Tray handed to a worker that hasn't ended yet; {@code reported} once the worker has reported its run. */
  /** @param preview a preview of the Pentaho Server's designer (CWDI-329) */
  public record ActiveDispatch(String workerId, Instant dispatchedAt, boolean reported, Long expectedHeapBytes,
      boolean preview) {

    public ActiveDispatch(String workerId, Instant dispatchedAt, boolean reported) {
      this(workerId, dispatchedAt, reported, null);
    }

    public ActiveDispatch(String workerId, Instant dispatchedAt, boolean reported, Long expectedHeapBytes) {
      this(workerId, dispatchedAt, reported, expectedHeapBytes, false);
    }
  }

  public List<ActiveDispatch> findActiveDispatches() {
    return jdbc.sql("""
            SELECT worker_id, dispatched_at, state, expected_heap_bytes, preview FROM tray_job
            WHERE state IN ('DISPATCHED', 'RUNNING') AND worker_id IS NOT NULL""")
        .query((rs, i) -> {
          long heap = rs.getLong("expected_heap_bytes");
          Long expected = rs.wasNull() ? null : heap;
          return new ActiveDispatch(rs.getString("worker_id"), instant(rs, "dispatched_at"),
              !"DISPATCHED".equals(rs.getString("state")), expected, rs.getBoolean("preview"));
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
        rs.getString("project_name"), rs.getString("waiting_code"), rs.getInt("dispatches"),
        rs.getString("run_id") == null ? null : new ServerPart(rs.getString("run_id"), rs.getString("source_kettle"),
            rs.getBoolean("needs_all_steps"), rs.getString("requested_by"), rs.getString("origin")),
        rs.getBoolean("preview"), rs.getString("plugins"), rs.getString("missing_plugins"), rs.getBoolean("long_run"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

package io.github.rmansoor.tray.history;

import io.github.rmansoor.tray.history.Estimator.PastRun;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The tables of CWDI-333: {@code tray_job_usage}, {@code tray_pipeline_stats} and {@code tray_pipeline_run}. */
@Repository
public class HistoryRepository {

  /** What a job that just ended adds to its pipeline's history. */
  public record EndedJob(String pipelineKey, String kind, String sourceType, String sourcePath,
      String sourceRepository, String sourceId, String name, String workerId, Instant startedAt, Instant endedAt) {}

  /** A job's usage samples. cpu values are null when the worker doesn't report processor time. */
  public record Usage(int samples, long concurrencySum, Long cpuFirst, Long cpuLast, long heapFirst, long heapPeak) {}

  private final JdbcClient jdbc;
  /** A savepoint inside the caller's transaction, so a lost race on a new pipeline's row can be undone alone. */
  private final org.springframework.transaction.support.TransactionTemplate nested;

  public HistoryRepository(JdbcClient jdbc, org.springframework.transaction.PlatformTransactionManager txManager) {
    this.jdbc = jdbc;
    this.nested = new org.springframework.transaction.support.TransactionTemplate(txManager);
    this.nested.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_NESTED);
  }

  public void assignKey(String jobId, String sourceId, String pipelineKey) {
    jdbc.sql("UPDATE tray_job SET source_id = ?, pipeline_key = ? WHERE job_id = ?")
        .params(sourceId, pipelineKey, jobId)
        .update();
  }

  /** Jobs the worker holds now (dispatched or running). */
  public List<String> activeJobs(String workerId) {
    return jdbc.sql("SELECT job_id FROM tray_job WHERE worker_id = ? AND state IN ('DISPATCHED', 'RUNNING')")
        .param(workerId)
        .query(String.class)
        .list();
  }

  public void sample(String jobId, String workerId, int concurrency, Long cpu, long heap, Instant now) {
    int changed = jdbc.sql("""
            UPDATE tray_job_usage SET samples = samples + 1, concurrency_sum = concurrency_sum + ?,
              cpu_first = COALESCE(cpu_first, ?), cpu_last = COALESCE(?, cpu_last),
              heap_peak = GREATEST(heap_peak, ?), updated_at = ?
            WHERE job_id = ? AND worker_id = ?""")
        .params(concurrency, cpu, cpu, heap, ts(now), jobId, workerId)
        .update();
    if (changed == 0) {
      // A job sent to another worker before (a retry) starts over: its old samples are of another machine.
      jdbc.sql("DELETE FROM tray_job_usage WHERE job_id = ?").param(jobId).update();
      jdbc.sql("""
              INSERT INTO tray_job_usage (job_id, worker_id, samples, concurrency_sum, cpu_first, cpu_last, heap_first,
                heap_peak, updated_at)
              VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?)""")
          .params(jobId, workerId, concurrency, cpu, cpu, heap, heap, ts(now))
          .update();
    }
  }

  public Optional<Usage> usage(String jobId, String workerId) {
    return jdbc.sql("""
            SELECT samples, concurrency_sum, cpu_first, cpu_last, heap_first, heap_peak FROM tray_job_usage
            WHERE job_id = ? AND worker_id = ?""")
        .params(jobId, workerId)
        .query((rs, i) -> new Usage(rs.getInt("samples"), rs.getLong("concurrency_sum"), longOrNull(rs, "cpu_first"),
            longOrNull(rs, "cpu_last"), rs.getLong("heap_first"), rs.getLong("heap_peak")))
        .optional();
  }

  public void deleteUsage(String jobId) {
    jdbc.sql("DELETE FROM tray_job_usage WHERE job_id = ?").param(jobId).update();
  }

  public Optional<EndedJob> endedJob(String jobId) {
    return jdbc.sql("""
            SELECT pipeline_key, kind, source_type, source_path, source_repository, source_id, name, worker_id,
              started_at, ended_at
            FROM tray_job WHERE job_id = ?""")
        .param(jobId)
        .query((rs, i) -> new EndedJob(rs.getString("pipeline_key"), rs.getString("kind"), rs.getString("source_type"),
            rs.getString("source_path"), rs.getString("source_repository"), rs.getString("source_id"),
            rs.getString("name"), rs.getString("worker_id"), instant(rs, "started_at"), instant(rs, "ended_at")))
        .optional();
  }

  public void insertRun(String pipelineKey, String jobId, String workerId, String outcome, Instant endedAt,
      Long durationMs, Long cpuMs, Long heapBytes, Double concurrency) {
    insertRun(pipelineKey, jobId, workerId, outcome, endedAt, durationMs, cpuMs, heapBytes, concurrency, false, null);
  }

  public void insertRun(String pipelineKey, String jobId, String workerId, String outcome, Instant endedAt,
      Long durationMs, Long cpuMs, Long heapBytes, Double concurrency, boolean cpuMeasured, Long allocatedBytes) {
    jdbc.sql("""
            INSERT INTO tray_pipeline_run (pipeline_key, job_id, worker_id, outcome, ended_at, duration_ms, cpu_ms,
              heap_bytes, concurrency, cpu_measured, allocated_bytes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
        .params(pipelineKey, jobId, workerId, outcome, ts(endedAt), durationMs, cpuMs, heapBytes, concurrency,
            cpuMeasured, allocatedBytes)
        .update();
  }

  /**
   * Adds one run to the pipeline's row, creating it the first time; the latest path and name win.
   *
   * <p>Two runs of a new pipeline can end at once on different workers, each in its own heartbeat. Both then find no
   * row and insert one, and the second insert fails on the key (seen on PostgreSQL in the CWDI-463 soak). That failure
   * used to fail the whole heartbeat, so the worker's report of its ended runs was lost until it sent it again. The
   * insert now runs in a savepoint: when another run's insert won, it is undone alone and the run is counted with an
   * update. A plain catch wouldn't do on PostgreSQL, which refuses every later statement of a transaction after an
   * error.
   */
  public void touchStats(EndedJob j, Instant at) {
    if (addToStats(j, at) == 0) {
      boolean inserted = Boolean.TRUE.equals(nested.execute(status -> {
        try {
          insertStats(j, at);
          return true;
        } catch (org.springframework.dao.DuplicateKeyException lostRace) {
          status.setRollbackOnly(); // back to the savepoint only
          return false;
        }
      }));
      if (!inserted) {
        addToStats(j, at);
      }
    }
  }

  private int addToStats(EndedJob j, Instant at) {
    return jdbc.sql("""
            UPDATE tray_pipeline_stats SET source_path = ?, source_repository = ?, source_id = ?, name = ?,
              runs_total = runs_total + 1, last_run_at = GREATEST(last_run_at, ?)
            WHERE pipeline_key = ?""")
        .params(j.sourcePath(), j.sourceRepository(), j.sourceId(), j.name(), ts(at), j.pipelineKey())
        .update();
  }

  private void insertStats(EndedJob j, Instant at) {
    jdbc.sql("""
            INSERT INTO tray_pipeline_stats (pipeline_key, kind, source_type, source_path, source_repository,
              source_id, name, runs_total, last_run_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)""")
        .params(j.pipelineKey(), j.kind(), j.sourceType(), j.sourcePath(), j.sourceRepository(), j.sourceId(),
            j.name(), ts(at))
        .update();
  }

  /** Keeps the newest {@code keep} runs of the pipeline. */
  public int trim(String pipelineKey, int keep) {
    Long oldestKept = jdbc.sql("""
            SELECT id FROM tray_pipeline_run WHERE pipeline_key = ? ORDER BY id DESC LIMIT 1 OFFSET ?""")
        .params(pipelineKey, keep - 1)
        .query(Long.class)
        .optional()
        .orElse(null);
    if (oldestKept == null) {
      return 0;
    }
    return jdbc.sql("DELETE FROM tray_pipeline_run WHERE pipeline_key = ? AND id < ?")
        .params(pipelineKey, oldestKept)
        .update();
  }

  /** Each pipeline's stored runs, newest first. */
  public Map<String, List<PastRun>> runs(Collection<String> keys) {
    Map<String, List<PastRun>> out = new HashMap<>();
    if (keys.isEmpty()) {
      return out;
    }
    String marks = String.join(",", keys.stream().map(k -> "?").toList());
    jdbc.sql("SELECT pipeline_key, outcome, duration_ms, cpu_ms, heap_bytes, concurrency, cpu_measured,"
            + " allocated_bytes FROM tray_pipeline_run"
            + " WHERE pipeline_key IN (" + marks + ") ORDER BY id DESC")
        .params(new ArrayList<>(keys))
        .query((RowCallbackHandler) rs -> out.computeIfAbsent(rs.getString("pipeline_key"), k -> new ArrayList<>())
            .add(new PastRun(rs.getString("outcome"), longOrNull(rs, "duration_ms"), longOrNull(rs, "cpu_ms"),
                longOrNull(rs, "heap_bytes"), doubleOrNull(rs, "concurrency"), rs.getBoolean("cpu_measured"),
                longOrNull(rs, "allocated_bytes"))));
    return out;
  }

  public Optional<String> pipelineKey(String jobId) {
    return jdbc.sql("SELECT pipeline_key FROM tray_job WHERE job_id = ?").param(jobId).query(String.class).optional();
  }

  /** Drops pipelines not run since {@code before}, with their runs. Returns the pipelines dropped. */
  public int pruneStats(Instant before) {
    jdbc.sql("""
            DELETE FROM tray_pipeline_run WHERE pipeline_key IN
              (SELECT pipeline_key FROM tray_pipeline_stats WHERE last_run_at < ?)""")
        .param(ts(before))
        .update();
    return jdbc.sql("DELETE FROM tray_pipeline_stats WHERE last_run_at < ?").param(ts(before)).update();
  }

  /** Usage rows of jobs that ended without a worker's report (lost, cancelled, timed out), once they are old. */
  public int pruneUsage(Instant before) {
    return jdbc.sql("""
            DELETE FROM tray_job_usage WHERE updated_at < ? AND job_id NOT IN
              (SELECT job_id FROM tray_job WHERE state IN ('DISPATCHED', 'RUNNING'))""")
        .param(ts(before))
        .update();
  }

  private static Long longOrNull(ResultSet rs, String column) throws SQLException {
    long v = rs.getLong(column);
    return rs.wasNull() ? null : v;
  }

  private static Double doubleOrNull(ResultSet rs, String column) throws SQLException {
    double v = rs.getDouble(column);
    return rs.wasNull() ? null : v;
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

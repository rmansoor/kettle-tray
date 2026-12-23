package io.github.rmansoor.tray.registry;

import jakarta.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for tray_worker and tray_worker_event. Labels and snapshot are stored as JSON text. */
@Repository
public class WorkerRepository {

  /** One tray_worker row. */
  public record WorkerRow(
      String workerId,
      String name,
      String advertisedUrl,
      String pdiVersion,
      String javaVersion,
      String os,
      int cpuCores,
      Long maxHeap,
      int slots,
      String labelsJson,
      WorkerState state,
      WorkerState desiredState,
      boolean approved,
      boolean legacy,
      Instant startedAt,
      Instant registeredAt,
      Instant lastHeartbeatAt,
      Instant leaseExpiresAt,
      long lastSeq,
      String snapshotJson,
      String capabilities,
      /** The plugins the worker reported at registration, as JSON (CWDI-364); null when it reported none. */
      String pluginsJson) {

    /** A worker that reported no plugins (CWDI-364 and before). */
    public WorkerRow(String workerId, String name, String advertisedUrl, String pdiVersion, String javaVersion,
        String os, int cpuCores, Long maxHeap, int slots, String labelsJson, WorkerState state,
        WorkerState desiredState, boolean approved, boolean legacy, Instant startedAt, Instant registeredAt,
        Instant lastHeartbeatAt, Instant leaseExpiresAt, long lastSeq, String snapshotJson, String capabilities) {
      this(workerId, name, advertisedUrl, pdiVersion, javaVersion, os, cpuCores, maxHeap, slots, labelsJson, state,
          desiredState, approved, legacy, startedAt, registeredAt, lastHeartbeatAt, leaseExpiresAt, lastSeq,
          snapshotJson, capabilities, null);
    }

    /** True when the worker's plugin advertised this capability at registration (CWDI-217). */
    public boolean can(String capability) {
      return capabilities != null && java.util.Arrays.asList(capabilities.split(",")).contains(capability);
    }

    /** When Tray last heard from the worker: its last heartbeat, or its registration. */
    public Instant lastSeenAt() {
      return lastHeartbeatAt != null ? lastHeartbeatAt : registeredAt;
    }
  }

  public record EventRow(Instant at, WorkerState fromState, WorkerState toState, String reason, String actor) {}

  private static final String COLUMNS =
      "worker_id, name, advertised_url, pdi_version, java_version, os, cpu_cores, max_heap, slots, labels,"
          + " state, desired_state, approved, legacy, started_at, registered_at, last_heartbeat_at,"
          + " lease_expires_at, last_seq, snapshot, capabilities, plugins";

  private final JdbcClient jdbc;
  private final WorkerSecrets secrets;

  public WorkerRepository(JdbcClient jdbc, WorkerSecrets secrets) {
    this.secrets = secrets;
    this.jdbc = jdbc;
  }

  public Optional<WorkerRow> find(String workerId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_worker WHERE worker_id = ?")
        .param(workerId)
        .query(WorkerRepository::mapWorker)
        .optional();
  }

  /** Locks the row for the rest of the transaction, so a heartbeat and the reaper can't interleave. */
  public Optional<WorkerRow> findForUpdate(String workerId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_worker WHERE worker_id = ? FOR UPDATE")
        .param(workerId)
        .query(WorkerRepository::mapWorker)
        .optional();
  }

  public List<WorkerRow> findAll() {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_worker ORDER BY name, worker_id")
        .query(WorkerRepository::mapWorker)
        .list();
  }

  public List<WorkerRow> findByStates(List<WorkerState> states) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_worker WHERE state IN (:states)")
        .param("states", states.stream().map(Enum::name).toList())
        .query(WorkerRepository::mapWorker)
        .list();
  }

  public void insert(WorkerRow w) {
    jdbc.sql("INSERT INTO tray_worker (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        .params(
            w.workerId(), w.name(), w.advertisedUrl(), w.pdiVersion(), w.javaVersion(), w.os(),
            w.cpuCores(), w.maxHeap(), w.slots(), w.labelsJson(), w.state().name(), w.desiredState().name(),
            w.approved(), w.legacy(), ts(w.startedAt()), ts(w.registeredAt()), ts(w.lastHeartbeatAt()),
            ts(w.leaseExpiresAt()), w.lastSeq(), w.snapshotJson(), w.capabilities(), w.pluginsJson())
        .update();
  }

  /** Rewrites every column but the key. */
  public void update(WorkerRow w) {
    jdbc.sql("""
            UPDATE tray_worker SET name = ?, advertised_url = ?, pdi_version = ?, java_version = ?, os = ?,
              cpu_cores = ?, max_heap = ?, slots = ?, labels = ?, state = ?, desired_state = ?, approved = ?,
              legacy = ?, started_at = ?, registered_at = ?, last_heartbeat_at = ?, lease_expires_at = ?,
              last_seq = ?, snapshot = ?, capabilities = ?, plugins = ?
            WHERE worker_id = ?""")
        .params(
            w.name(), w.advertisedUrl(), w.pdiVersion(), w.javaVersion(), w.os(), w.cpuCores(), w.maxHeap(),
            w.slots(), w.labelsJson(), w.state().name(), w.desiredState().name(), w.approved(), w.legacy(),
            ts(w.startedAt()), ts(w.registeredAt()), ts(w.lastHeartbeatAt()), ts(w.leaseExpiresAt()),
            w.lastSeq(), w.snapshotJson(), w.capabilities(), w.pluginsJson(), w.workerId())
        .update();
  }

  /**
   * Moves a worker from {@code from} to {@code to} only if it is still in {@code from}; returns false
   * when a heartbeat or another request changed it first.
   */
  public boolean compareAndSetState(String workerId, WorkerState from, WorkerState to) {
    return jdbc.sql("UPDATE tray_worker SET state = ? WHERE worker_id = ? AND state = ?")
            .params(to.name(), workerId, from.name())
            .update()
        == 1;
  }

  /** What to sign calls to this worker with, or null until it has reported since Tray started (see WorkerSecrets). */
  public String findSigningHash(String workerId) {
    return secrets.signingHash(workerId, findSecretHash(workerId));
  }

  /** An older Tray stored what it signs with. Replaces that by the check value, before anything else runs. */
  @PostConstruct
  public void replaceStoredSigningHashes() {
    for (String column : new String[] {"secret_hash", "revoked_secret_hash"}) {
      List<String> old = jdbc.sql("SELECT " + column + " FROM tray_worker WHERE " + column + " IS NOT NULL AND "
          + column + " NOT LIKE 'v2:%'").query(String.class).list();
      for (String hash : old) {
        jdbc.sql("UPDATE tray_worker SET " + column + " = ? WHERE " + column + " = ?")
            .params(WorkerSecrets.checkValueOf(hash), hash).update();
      }
    }
  }

  /** The stored check value of the worker's secret, or null when the worker has none (new, or reset by an admin). */
  public String findSecretHash(String workerId) {
    // A list, not Optional/findFirst: the column is NULL after a reset, and those reject a null element.
    java.util.List<String> rows = jdbc.sql("SELECT secret_hash FROM tray_worker WHERE worker_id = ?")
        .param(workerId)
        .query((rs, n) -> rs.getString(1))
        .list();
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** The hash of the secret an admin last reset, or null. */
  public String findRevokedSecretHash(String workerId) {
    java.util.List<String> rows = jdbc.sql("SELECT revoked_secret_hash FROM tray_worker WHERE worker_id = ?")
        .param(workerId)
        .query((rs, n) -> rs.getString(1))
        .list();
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** Moves the current secret to revoked; the next registration gets a new one. */
  // ---- Server runs: the worker's keys and an administrator's approval.

  /** What is stored for a worker's server runs; null fields when it offered no keys or nobody approved them. */
  public record ServerRunsRow(String runKeysJson, String fingerprint, String approvalJson) {}

  public ServerRunsRow findServerRuns(String workerId) {
    return jdbc.sql("SELECT run_keys, run_keys_fingerprint, server_runs_approval FROM tray_worker WHERE worker_id = ?")
        .param(workerId)
        .query((rs, i) -> new ServerRunsRow(rs.getString(1), rs.getString(2), rs.getString(3)))
        .optional()
        .orElse(new ServerRunsRow(null, null, null));
  }

  public void setRunKeys(String workerId, String runKeysJson, String fingerprint) {
    jdbc.sql("UPDATE tray_worker SET run_keys = ?, run_keys_fingerprint = ? WHERE worker_id = ?")
        .params(runKeysJson, fingerprint, workerId)
        .update();
  }

  public void setServerRunsApproval(String workerId, String approvalJson) {
    jdbc.sql("UPDATE tray_worker SET server_runs_approval = ? WHERE worker_id = ?").params(approvalJson, workerId)
        .update();
  }

  /**
   * Records that the bundled worker's keys with this fingerprint were approved by Tray itself. False when they already
   * were once: that approval is never given again.
   */
  public boolean claimBundledApproval(String fingerprint, String workerId, Instant at) {
    if (jdbc.sql("SELECT COUNT(*) FROM tray_bundled_approval WHERE fingerprint = ?").param(fingerprint)
        .query(Long.class).single() > 0) {
      return false;
    }
    return jdbc.sql("INSERT INTO tray_bundled_approval (fingerprint, worker_id, approved_at) VALUES (?, ?, ?)")
        .params(fingerprint, workerId, OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
        .update() == 1;
  }

  public void revokeSecret(String workerId) {
    jdbc.sql("UPDATE tray_worker SET revoked_secret_hash = secret_hash, secret_hash = NULL WHERE worker_id = ?"
            + " AND secret_hash IS NOT NULL")
        .param(workerId)
        .update();
  }

  public void setSecretHash(String workerId, String hash) {
    jdbc.sql("UPDATE tray_worker SET secret_hash = ? WHERE worker_id = ?").params(hash, workerId).update();
  }

  /** Marks a worker approved (CWDI-179) and sets its state. */
  public void approve(String workerId, WorkerState state) {
    jdbc.sql("UPDATE tray_worker SET approved = ?, state = ? WHERE worker_id = ?")
        .params(true, state.name(), workerId)
        .update();
  }

  /** Sets what the worker is and what an admin wants it to be (drain / resume). */
  public void setStates(String workerId, WorkerState state, WorkerState desiredState) {
    jdbc.sql("UPDATE tray_worker SET state = ?, desired_state = ? WHERE worker_id = ?")
        .params(state.name(), desiredState.name(), workerId)
        .update();
  }

  /** True while the worker is shutting down and drained itself (CWDI-181); cleared when it registers again. */
  public boolean isSelfDrained(String workerId) {
    return jdbc.sql("SELECT COUNT(*) FROM tray_worker WHERE worker_id = ? AND self_drained = ?")
        .params(workerId, true).query(Integer.class).single() > 0;
  }

  public void setSelfDrained(String workerId, boolean selfDrained) {
    jdbc.sql("UPDATE tray_worker SET self_drained = ? WHERE worker_id = ?").params(selfDrained, workerId).update();
  }

  public void delete(String workerId) {
    jdbc.sql("DELETE FROM tray_worker_event WHERE worker_id = ?").param(workerId).update();
    jdbc.sql("DELETE FROM tray_worker_rest WHERE worker_id = ?").param(workerId).update();
    jdbc.sql("DELETE FROM tray_worker WHERE worker_id = ?").param(workerId).update();
  }

  public void insertEvent(String workerId, Instant at, WorkerState from, WorkerState to, String reason, String actor) {
    jdbc.sql("""
            INSERT INTO tray_worker_event (worker_id, event_at, from_state, to_state, reason, actor)
            VALUES (?, ?, ?, ?, ?, ?)""")
        .params(workerId, ts(at), from == null ? null : from.name(), to.name(), reason, actor)
        .update();
  }

  /** State history, newest first. */
  public List<EventRow> findEvents(String workerId) {
    return jdbc.sql("""
            SELECT event_at, from_state, to_state, reason, actor FROM tray_worker_event
            WHERE worker_id = ? ORDER BY event_at DESC, id DESC""")
        .param(workerId)
        .query((rs, n) -> new EventRow(
            instant(rs, "event_at"),
            state(rs.getString("from_state")),
            WorkerState.valueOf(rs.getString("to_state")),
            rs.getString("reason"),
            rs.getString("actor")))
        .list();
  }

  public int deleteEventsBefore(Instant cutoff) {
    return jdbc.sql("DELETE FROM tray_worker_event WHERE event_at < ?").param(ts(cutoff)).update();
  }

  private static WorkerRow mapWorker(ResultSet rs, int rowNum) throws SQLException {
    long maxHeap = rs.getLong("max_heap");
    Long maxHeapOrNull = rs.wasNull() ? null : maxHeap;
    return new WorkerRow(
        rs.getString("worker_id"),
        rs.getString("name"),
        rs.getString("advertised_url"),
        rs.getString("pdi_version"),
        rs.getString("java_version"),
        rs.getString("os"),
        rs.getInt("cpu_cores"),
        maxHeapOrNull,
        rs.getInt("slots"),
        rs.getString("labels"),
        WorkerState.valueOf(rs.getString("state")),
        WorkerState.valueOf(rs.getString("desired_state")),
        rs.getBoolean("approved"),
        rs.getBoolean("legacy"),
        instant(rs, "started_at"),
        instant(rs, "registered_at"),
        instant(rs, "last_heartbeat_at"),
        instant(rs, "lease_expires_at"),
        rs.getLong("last_seq"),
        rs.getString("snapshot"),
        rs.getString("capabilities"),
        rs.getString("plugins"));
  }

  private static WorkerState state(String s) {
    return s == null ? null : WorkerState.valueOf(s);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.atOffset(ZoneOffset.UTC);
  }
}

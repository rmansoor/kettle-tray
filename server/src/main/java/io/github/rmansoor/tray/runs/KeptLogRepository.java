package io.github.rmansoor.tray.runs;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The {@code tray_run_log} table (CWDI-250). Holds only encrypted content. */
@Repository
class KeptLogRepository {

  /**
   * WANTED: to be fetched. KEPT. UNAVAILABLE: given up, {@code reason} says why. EXPIRED: its time was over. DROPPED:
   * deleted early to make room.
   */
  enum State { WANTED, KEPT, UNAVAILABLE, EXPIRED, DROPPED }

  record Row(String workerId, String carteId, State state, Instant reportedEnd, Instant keepFrom, Instant wantedAt,
      Instant nextTryAt, int tries, String reason, Instant keptAt, String keyId, boolean shortened, boolean truncated,
      boolean hasDetails) {}

  private static final String COLUMNS = "worker_id, carte_id, state, reported_end, keep_from, wanted_at, next_try_at,"
      + " tries, reason, kept_at, key_id, shortened, truncated, details_data IS NOT NULL AS has_details";
  private static final String KEY = " WHERE worker_id = ? AND carte_id = ?";

  private final JdbcClient jdbc;

  KeptLogRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  Optional<Row> find(String workerId, String carteId) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_run_log" + KEY).params(workerId, carteId)
        .query(KeptLogRepository::map).optional();
  }

  void want(String workerId, String carteId, Instant reportedEnd, Instant keepFrom, Instant now) {
    jdbc.sql("""
            INSERT INTO tray_run_log (worker_id, carte_id, state, reported_end, keep_from, wanted_at, next_try_at,
              tries, shortened, truncated, size_bytes)
            VALUES (?, ?, 'wanted', ?, ?, ?, ?, 0, FALSE, FALSE, 0)""")
        .params(workerId, carteId, ts(reportedEnd), ts(keepFrom), ts(now), ts(now)).update();
  }

  void delete(String workerId, String carteId) {
    jdbc.sql("DELETE FROM tray_run_log" + KEY).params(workerId, carteId).update();
  }

  /** The log that has waited longest for its next try. */
  Optional<Row> nextDue(Instant now) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM tray_run_log WHERE state = 'wanted' AND next_try_at <= ?"
            + " ORDER BY next_try_at, worker_id, carte_id LIMIT 1")
        .param(ts(now)).query(KeptLogRepository::map).optional();
  }

  /** Moves the next try on; false when somebody else did. */
  boolean claim(Row r, Instant until) {
    return jdbc.sql("UPDATE tray_run_log SET next_try_at = ?" + KEY + " AND state = 'wanted' AND next_try_at = ?")
        .params(ts(until), r.workerId(), r.carteId(), ts(r.nextTryAt())).update() == 1;
  }

  /** Only for the log that was asked for: the run may have been started again, or deleted, meanwhile. */
  private static final String STILL_WANTED = KEY + " AND state = 'wanted' AND wanted_at = ?";

  void retry(Row r, Instant at, String reason) {
    jdbc.sql("UPDATE tray_run_log SET next_try_at = ?, tries = tries + 1, reason = ?" + STILL_WANTED)
        .params(ts(at), reason, r.workerId(), r.carteId(), ts(r.wantedAt())).update();
  }

  /** Asks again at {@code at} without counting a try (CWDI-651). */
  void later(Row r, Instant at, String reason) {
    jdbc.sql("UPDATE tray_run_log SET next_try_at = ?, reason = ?" + STILL_WANTED)
        .params(ts(at), reason, r.workerId(), r.carteId(), ts(r.wantedAt())).update();
  }

  void giveUp(Row r, String reason) {
    jdbc.sql("UPDATE tray_run_log SET state = 'unavailable', tries = tries + 1, reason = ?" + STILL_WANTED)
        .params(reason, r.workerId(), r.carteId(), ts(r.wantedAt())).update();
  }

  boolean keep(Row r, Instant now, String keyId, byte[] log, byte[] details, boolean shortened, boolean truncated) {
    return jdbc.sql("UPDATE tray_run_log SET state = 'kept', reason = NULL, kept_at = ?, key_id = ?, shortened = ?,"
            + " truncated = ?, size_bytes = ?, log_data = ?, details_data = ?" + STILL_WANTED)
        .param(1, ts(now)).param(2, keyId).param(3, shortened).param(4, truncated)
        .param(5, (long) log.length + (details == null ? 0 : details.length))
        .param(6, log, java.sql.Types.BINARY).param(7, details, java.sql.Types.BINARY)
        .param(8, r.workerId()).param(9, r.carteId()).param(10, ts(r.wantedAt())).update() == 1;
  }

  byte[] data(Row r, boolean details) {
    return jdbc.sql("SELECT " + (details ? "details_data" : "log_data") + " FROM tray_run_log" + KEY + " AND state = 'kept'")
        .params(r.workerId(), r.carteId()).query((rs, i) -> rs.getBytes(1)).list().stream()
        .filter(java.util.Objects::nonNull).findFirst().orElse(null);
  }

  int expire(Instant endedBefore) {
    return jdbc.sql("UPDATE tray_run_log SET state = 'expired', size_bytes = 0, log_data = NULL, details_data = NULL"
        + " WHERE state IN ('kept', 'wanted') AND keep_from <= ?").param(ts(endedBefore)).update();
  }

  long totalSize() {
    return jdbc.sql("SELECT COALESCE(SUM(size_bytes), 0) FROM tray_run_log WHERE state = 'kept'").query(Long.class).single();
  }

  /** Deletes the log of the run that ended first; false when none is left. */
  boolean dropOldest() {
    Optional<Row> oldest = jdbc.sql("SELECT " + COLUMNS + " FROM tray_run_log WHERE state = 'kept'"
        + " ORDER BY keep_from, worker_id, carte_id LIMIT 1").query(KeptLogRepository::map).optional();
    oldest.ifPresent(r -> jdbc.sql("UPDATE tray_run_log SET state = 'dropped', size_bytes = 0, log_data = NULL,"
        + " details_data = NULL" + KEY).params(r.workerId(), r.carteId()).update());
    return oldest.isPresent();
  }

  private static Row map(ResultSet rs, int i) throws SQLException {
    return new Row(rs.getString("worker_id"), rs.getString("carte_id"),
        State.valueOf(rs.getString("state").toUpperCase(Locale.ROOT)), instant(rs, "reported_end"),
        instant(rs, "keep_from"), instant(rs, "wanted_at"), instant(rs, "next_try_at"), rs.getInt("tries"),
        rs.getString("reason"), instant(rs, "kept_at"), rs.getString("key_id"), rs.getBoolean("shortened"),
        rs.getBoolean("truncated"), rs.getBoolean("has_details"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  /** Databases keep microseconds; a finer time would never be found again. */
  private static OffsetDateTime ts(Instant i) {
    return i == null ? null : i.truncatedTo(java.time.temporal.ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
  }
}

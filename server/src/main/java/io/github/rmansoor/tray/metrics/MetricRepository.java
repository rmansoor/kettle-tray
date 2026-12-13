package io.github.rmansoor.tray.metrics;

import io.github.rmansoor.tray.api.Dtos.Metrics;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The tray_metric buckets (V8). */
@Repository
public class MetricRepository {

  /** One stored bucket: sums, counts and maxes. */
  public record Bucket(
      Instant at, int samples, int loadSamples, double loadSum, double loadMax, long heapSum, long heapMax,
      long slotsSum, int slotsMax, long threadsSum, int threadsMax) {}

  private final JdbcClient jdbc;

  MetricRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Adds one heartbeat to a bucket. Callers hold the worker's row lock (the heartbeat does), so update-then-insert
   * can't race with another heartbeat of the same worker.
   */
  void add(String workerId, char resolution, Instant bucket, Metrics m) {
    boolean hasLoad = m.loadAverage() != null && m.loadAverage() >= 0;
    double load = hasLoad ? m.loadAverage() : 0;
    double loadMax = hasLoad ? m.loadAverage() : -1;
    long heap = m.heapUsedBytes();
    int slots = m.slotsInUse();
    int threads = m.threadCount();
    int updated = jdbc.sql("""
            UPDATE tray_metric SET samples = samples + 1, load_samples = load_samples + ?, load_sum = load_sum + ?,
              load_max = GREATEST(load_max, ?), heap_sum = heap_sum + ?, heap_max = GREATEST(heap_max, ?),
              slots_sum = slots_sum + ?, slots_max = GREATEST(slots_max, ?), threads_sum = threads_sum + ?,
              threads_max = GREATEST(threads_max, ?)
            WHERE worker_id = ? AND resolution = ? AND bucket = ?""")
        .params(hasLoad ? 1 : 0, load, loadMax, heap, heap, slots, slots, threads, threads, workerId,
            String.valueOf(resolution), ts(bucket))
        .update();
    if (updated == 0) {
      jdbc.sql("""
              INSERT INTO tray_metric (worker_id, resolution, bucket, samples, load_samples, load_sum, load_max,
                heap_sum, heap_max, slots_sum, slots_max, threads_sum, threads_max)
              VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
          .params(workerId, String.valueOf(resolution), ts(bucket), hasLoad ? 1 : 0, load, loadMax, heap, heap,
              slots, slots, threads, threads)
          .update();
    }
  }

  /** Buckets with {@code from <= at < to}, oldest first. */
  List<Bucket> find(String workerId, char resolution, Instant from, Instant to) {
    return jdbc.sql("""
            SELECT bucket, samples, load_samples, load_sum, load_max, heap_sum, heap_max, slots_sum, slots_max,
              threads_sum, threads_max
            FROM tray_metric WHERE worker_id = ? AND resolution = ? AND bucket >= ? AND bucket < ?
            ORDER BY bucket""")
        .params(workerId, String.valueOf(resolution), ts(from), ts(to))
        .query((rs, i) -> new Bucket(rs.getObject("bucket", OffsetDateTime.class).toInstant(), rs.getInt("samples"),
            rs.getInt("load_samples"), rs.getDouble("load_sum"), rs.getDouble("load_max"), rs.getLong("heap_sum"),
            rs.getLong("heap_max"), rs.getLong("slots_sum"), rs.getInt("slots_max"), rs.getLong("threads_sum"),
            rs.getInt("threads_max")))
        .list();
  }

  /** Deletes buckets of one resolution that start before {@code before}; returns how many. */
  int deleteBefore(char resolution, Instant before) {
    return jdbc.sql("DELETE FROM tray_metric WHERE resolution = ? AND bucket < ?")
        .params(String.valueOf(resolution), ts(before))
        .update();
  }

  private static OffsetDateTime ts(Instant i) {
    return i.atOffset(ZoneOffset.UTC);
  }
}

package io.github.rmansoor.tray.metrics;

import io.github.rmansoor.tray.api.Dtos.MetricPoint;
import io.github.rmansoor.tray.api.Dtos.MetricSeries;
import io.github.rmansoor.tray.api.Dtos.Metrics;
import io.github.rmansoor.tray.metrics.MetricRepository.Bucket;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.WorkerRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Worker metric roll-ups (CWDI-176). Every heartbeat lands in a 1-minute and a 1-hour bucket. Minute buckets are kept
 * for 7 days and hour buckets for 90; reads fold minutes into 5-minute steps when asked.
 */
@Service
public class MetricService {

  static final Duration MINUTE_RETENTION = Duration.ofDays(7);
  static final Duration HOUR_RETENTION = Duration.ofDays(90);
  /** Longest range served at each step, so a chart never gets more than ~2,000 points. */
  static final Duration MAX_RANGE_1M = Duration.ofHours(24);
  static final Duration MAX_RANGE_5M = Duration.ofDays(7);

  private final MetricRepository repo;
  private final WorkerRepository workers;
  private final Clock clock;

  MetricService(MetricRepository repo, WorkerRepository workers, Clock clock) {
    this.repo = repo;
    this.workers = workers;
    this.clock = clock;
  }

  /** Adds a heartbeat's metrics, bucketed by Tray's clock (the worker's may be off). Runs in the heartbeat's transaction. */
  public void record(String workerId, Metrics metrics, Instant now) {
    repo.add(workerId, 'm', now.truncatedTo(ChronoUnit.MINUTES), metrics);
    repo.add(workerId, 'h', now.truncatedTo(ChronoUnit.HOURS), metrics);
  }

  /**
   * The series for {@code [from, to)}. The step is the one asked for, or coarser when the range needs it: 1m serves
   * up to 24 h, 5m up to 7 days, and anything reaching back past the 7 days of minute data is served from hours.
   */
  @Transactional(readOnly = true)
  public MetricSeries series(String workerId, Instant from, Instant to, String step) {
    workers.find(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    Instant now = clock.instant();
    Instant end = to == null ? now : to;
    if (from == null || !from.isBefore(end)) {
      throw invalid("from must be before to");
    }
    if (Duration.between(from, end).compareTo(HOUR_RETENTION) > 0) {
      throw invalid("the range can be at most 90 days");
    }
    String asked = step == null ? "1m" : step;
    if (!List.of("1m", "5m", "1h").contains(asked)) {
      throw invalid("step must be 1m, 5m or 1h");
    }
    Duration range = Duration.between(from, end);
    String used = asked;
    if (used.equals("1m") && range.compareTo(MAX_RANGE_1M) > 0) {
      used = "5m";
    }
    if (used.equals("5m") && (range.compareTo(MAX_RANGE_5M) > 0 || from.isBefore(now.minus(MINUTE_RETENTION)))) {
      used = "1h";
    }
    if (used.equals("1m") && from.isBefore(now.minus(MINUTE_RETENTION))) {
      used = "1h";
    }

    List<Bucket> buckets;
    long stepSeconds;
    switch (used) {
      case "1h" -> {
        buckets = repo.find(workerId, 'h', from.truncatedTo(ChronoUnit.HOURS), end);
        stepSeconds = 3600;
      }
      case "5m" -> {
        buckets = repo.find(workerId, 'm', floor(from, 300), end);
        stepSeconds = 300;
      }
      default -> {
        buckets = repo.find(workerId, 'm', from.truncatedTo(ChronoUnit.MINUTES), end);
        stepSeconds = 60;
      }
    }
    return new MetricSeries(workerId, used, fold(buckets, stepSeconds));
  }

  /** Drops minute buckets older than 7 days and hour buckets older than 90. */
  @Transactional
  public int prune() {
    Instant now = clock.instant();
    return repo.deleteBefore('m', now.minus(MINUTE_RETENTION)) + repo.deleteBefore('h', now.minus(HOUR_RETENTION));
  }

  /** Merges buckets that fall in the same step (only 5m merges anything) and turns them into points. */
  private static List<MetricPoint> fold(List<Bucket> buckets, long stepSeconds) {
    List<MetricPoint> points = new ArrayList<>();
    Bucket acc = null;
    for (Bucket b : buckets) {
      Instant at = floor(b.at(), stepSeconds);
      if (acc != null && acc.at().equals(at)) {
        acc = new Bucket(at, acc.samples() + b.samples(), acc.loadSamples() + b.loadSamples(),
            acc.loadSum() + b.loadSum(), Math.max(acc.loadMax(), b.loadMax()), acc.heapSum() + b.heapSum(),
            Math.max(acc.heapMax(), b.heapMax()), acc.slotsSum() + b.slotsSum(), Math.max(acc.slotsMax(), b.slotsMax()),
            acc.threadsSum() + b.threadsSum(), Math.max(acc.threadsMax(), b.threadsMax()));
        continue;
      }
      if (acc != null) {
        points.add(point(acc));
      }
      acc = new Bucket(at, b.samples(), b.loadSamples(), b.loadSum(), b.loadMax(), b.heapSum(), b.heapMax(),
          b.slotsSum(), b.slotsMax(), b.threadsSum(), b.threadsMax());
    }
    if (acc != null) {
      points.add(point(acc));
    }
    return points;
  }

  private static MetricPoint point(Bucket b) {
    double n = b.samples();
    boolean load = b.loadSamples() > 0;
    return new MetricPoint(b.at(),
        load ? round(b.loadSum() / b.loadSamples()) : null, load ? round(b.loadMax()) : null,
        Math.round(b.heapSum() / n), b.heapMax(),
        round(b.slotsSum() / n), b.slotsMax(),
        round(b.threadsSum() / n), b.threadsMax());
  }

  private static double round(double v) {
    return Math.round(v * 100) / 100.0;
  }

  private static Instant floor(Instant t, long seconds) {
    return Instant.ofEpochSecond(Math.floorDiv(t.getEpochSecond(), seconds) * seconds);
  }

  private static ApiException invalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", message);
  }
}

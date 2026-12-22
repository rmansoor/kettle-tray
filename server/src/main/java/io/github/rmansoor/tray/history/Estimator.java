package io.github.rmansoor.tray.history;

import io.github.rmansoor.tray.api.Dtos.Expected;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Turns a pipeline's past runs into what to expect of its next one (CWDI-333). Pure, so it is easy to test.
 *
 * <ul>
 *   <li>Time: the median and the 90th percentile of runs that finished. Tray measures these itself.</li>
 *   <li>Memory and processor: estimates. A heartbeat reports the whole worker, so each run's figure was divided by the
 *   runs the worker held at the time; here a run that had the worker to itself weighs more (weight 1 / concurrency),
 *   and the weighted median is taken, so one odd run doesn't move it far.</li>
 *   <li>Nothing is expected from fewer than {@link #MIN_RUNS} runs: such a pipeline is placed as if it had no history.
 *   </li>
 * </ul>
 */
public final class Estimator {

  public static final int MIN_RUNS = 3;

  /** One ended attempt as stored. cpuMs, heapBytes and concurrency are null without usage samples. */
  public record PastRun(String outcome, Long durationMs, Long cpuMs, Long heapBytes, Double concurrency) {}

  private Estimator() {}

  /** Null when there are fewer than MIN_RUNS finished runs. */
  public static Expected expect(List<PastRun> runs) {
    List<Long> times = runs.stream()
        .filter(r -> "FINISHED".equals(r.outcome()) && r.durationMs() != null)
        .map(PastRun::durationMs)
        .sorted()
        .toList();
    if (times.size() < MIN_RUNS) {
      return null;
    }
    List<PastRun> measured = runs.stream()
        .filter(r -> "FINISHED".equals(r.outcome()) && r.cpuMs() != null && r.heapBytes() != null)
        .toList();
    Long heap = null;
    Long cpu = null;
    if (measured.size() >= MIN_RUNS) {
      heap = weightedMedian(measured, PastRun::heapBytes);
      cpu = weightedMedian(measured, PastRun::cpuMs);
    }
    return new Expected(percentile(times, 50), percentile(times, 90), times.size(), heap, cpu, measured.size(),
        "estimate");
  }

  /** Nearest-rank percentile of a sorted list. */
  static long percentile(List<Long> sorted, int p) {
    int rank = (int) Math.ceil(p / 100.0 * sorted.size());
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
  }

  static long weightedMedian(List<PastRun> runs, java.util.function.Function<PastRun, Long> value) {
    record W(long v, double w) {}
    List<W> ws = new ArrayList<>();
    double total = 0;
    for (PastRun r : runs) {
      double c = r.concurrency() == null || r.concurrency() < 1 ? 1 : r.concurrency();
      ws.add(new W(value.apply(r), 1 / c));
      total += 1 / c;
    }
    ws.sort(Comparator.comparingLong(W::v));
    double half = total / 2;
    double seen = 0;
    for (W w : ws) {
      seen += w.w();
      if (seen >= half - 1e-12) {
        return w.v();
      }
    }
    return ws.get(ws.size() - 1).v();
  }
}

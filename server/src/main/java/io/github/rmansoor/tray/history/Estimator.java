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
 *   <li>Memory and processor: estimates, except the processor time a worker measured for a run itself (CWDI-368). A heartbeat reports the whole worker, so each run's figure was divided by the
 *   runs the worker held at the time; here a run that had the worker to itself weighs more (weight 1 / concurrency),
 *   and the weighted median is taken, so one odd run doesn't move it far.</li>
 *   <li>Nothing is expected from fewer than {@link #MIN_RUNS} runs: such a pipeline is placed as if it had no history.
 *   </li>
 * </ul>
 */
public final class Estimator {

  public static final int MIN_RUNS = 3;

  /**
   * One ended attempt as stored. cpuMs, heapBytes and concurrency are null without usage samples. cpuMeasured: cpuMs is
   * the worker's own figure for the run (CWDI-368), not an estimate; allocatedBytes is only ever measured.
   */
  public record PastRun(String outcome, Long durationMs, Long cpuMs, Long heapBytes, Double concurrency,
      boolean cpuMeasured, Long allocatedBytes) {

    public PastRun(String outcome, Long durationMs, Long cpuMs, Long heapBytes, Double concurrency) {
      this(outcome, durationMs, cpuMs, heapBytes, concurrency, false, null);
    }
  }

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
    List<PastRun> finished = runs.stream().filter(r -> "FINISHED".equals(r.outcome())).toList();
    List<PastRun> withHeap = finished.stream().filter(r -> r.heapBytes() != null).toList();
    List<PastRun> withCpu = finished.stream().filter(r -> r.cpuMs() != null).toList();
    List<PastRun> withAllocated = finished.stream().filter(r -> r.allocatedBytes() != null).toList();
    Long heap = withHeap.size() >= MIN_RUNS ? weightedMedian(withHeap, PastRun::heapBytes) : null;
    Long cpu = null;
    String cpuBasis = null;
    if (withCpu.size() >= MIN_RUNS) {
      cpu = weightedMedian(withCpu, PastRun::cpuMs, PastRun::cpuMeasured); // CWDI-368
      long exact = withCpu.stream().filter(PastRun::cpuMeasured).count();
      cpuBasis = exact == withCpu.size() ? "measured" : exact == 0 ? "estimate" : "mixed";
    }
    Long allocated = withAllocated.size() >= MIN_RUNS
        ? percentile(withAllocated.stream().map(PastRun::allocatedBytes).sorted().toList(), 50)
        : null;
    return new Expected(percentile(times, 50), percentile(times, 90), times.size(), heap, cpu, withHeap.size(),
        "estimate", withCpu.size(), cpuBasis, allocated, withAllocated.size());
  }

  /** Nearest-rank percentile of a sorted list. */
  static long percentile(List<Long> sorted, int p) {
    int rank = (int) Math.ceil(p / 100.0 * sorted.size());
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
  }

  static long weightedMedian(List<PastRun> runs, java.util.function.Function<PastRun, Long> value) {
    return weightedMedian(runs, value, r -> false);
  }

  /** own: the run's figure is its own measurement, so it weighs fully however many runs shared the worker. */
  static long weightedMedian(List<PastRun> runs, java.util.function.Function<PastRun, Long> value,
      java.util.function.Predicate<PastRun> own) {
    record W(long v, double w) {}
    List<W> ws = new ArrayList<>();
    double total = 0;
    for (PastRun r : runs) {
      double c = own.test(r) || r.concurrency() == null || r.concurrency() < 1 ? 1 : r.concurrency();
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

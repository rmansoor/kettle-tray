package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.jobs.placement.WorkerLoad;
import io.github.rmansoor.tray.registry.WorkerState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * How long each queued job will probably wait for a worker (CWDI-336): a range, never a promise.
 *
 * <p>One pass plays the whole queue forward over the workers' slots, so a list of many queued jobs costs one pass,
 * not one per job. Each slot of a worker that can take work comes free now, or when the run it holds is expected to
 * end. The queued jobs, in Tray's order, each take the slot that frees first on a worker they may run on (its labels);
 * a job's wait is when that slot frees. This is the jobs ahead divided over the free slots, with runs already going and
 * label limits counted, rather than a plain sum.
 *
 * <p>It plays the queue twice: with each pipeline's usual time for the low end, and with its "usually at most" time
 * (90th percentile) for the high end. A run or job without history counts as nothing for the low end and leaves the
 * high end open. Pure, so it is easy to test.
 */
public final class WaitForecast {

  /** Stands for "open": the high end has a run or job ahead whose time Tray can't tell. */
  static final long OPEN = Long.MAX_VALUE;

  /** A run a worker holds now. Times are what is left of it, in ms; null when Tray can't tell. */
  public record Held(String workerId, Long remainingLowMs, Long remainingHighMs) {}

  /** A queued job, in queue order. Times are its expected run time, in ms; null without history. */
  public record Queued(String jobId, Map<String, String> requiredLabels, Long lowMs, Long highMs) {}

  /**
   * @param highMs null when the high end is open
   * @param unknownAhead runs and queued jobs ahead of it whose time Tray can't tell
   */
  public record Wait(long lowMs, Long highMs, int unknownAhead) {}

  private WaitForecast() {}

  /** Each queued job's wait; a job no worker could ever take is left out. */
  public static Map<String, Wait> forecast(List<WorkerLoad> workers, List<Held> held, List<Queued> queue) {
    List<WorkerLoad> usable = workers.stream().filter(w -> w.state() == WorkerState.ONLINE && w.slots() > 0).toList();
    Map<String, Long> low = play(usable, held, queue, true);
    Map<String, Long> high = play(usable, held, queue, false);
    Map<String, Wait> out = new HashMap<>();
    int unknown = (int) held.stream().filter(h -> h.remainingLowMs() == null || h.remainingHighMs() == null).count();
    for (Queued q : queue) {
      Long l = low.get(q.jobId());
      if (l != null) {
        Long h = high.get(q.jobId());
        out.put(q.jobId(), new Wait(l, h == null || h == OPEN ? null : h, unknown));
      }
      if (q.lowMs() == null || q.highMs() == null) {
        unknown++;
      }
    }
    return out;
  }

  private static Map<String, Long> play(List<WorkerLoad> workers, List<Held> held, List<Queued> queue, boolean low) {
    Map<String, PriorityQueue<Long>> slots = new HashMap<>();
    Map<String, List<Long>> busy = new HashMap<>();
    for (Held h : held) {
      Long t = low ? h.remainingLowMs() : h.remainingHighMs();
      busy.computeIfAbsent(h.workerId(), k -> new ArrayList<>()).add(t == null ? (low ? 0 : OPEN) : Math.max(0, t));
    }
    for (WorkerLoad w : workers) {
      PriorityQueue<Long> free = new PriorityQueue<>();
      List<Long> runs = busy.getOrDefault(w.workerId(), List.of());
      // Slots busy with work Tray didn't send (its heartbeat counts them) end at a time Tray can't tell.
      int other = Math.max(0, w.slotsInUse() + w.inFlight() - runs.size());
      for (int i = 0; i < w.slots(); i++) {
        if (i < runs.size()) {
          free.add(runs.get(i));
        } else if (i < runs.size() + other) {
          free.add(low ? 0 : OPEN);
        } else {
          free.add(0L);
        }
      }
      slots.put(w.workerId(), free);
    }
    Map<String, Long> waits = new HashMap<>();
    for (Queued q : queue) {
      String best = null;
      long start = 0;
      // As placement does (CWDI-335): a resting worker counts only when no other worker could take the job.
      boolean someoneAwake = workers.stream().anyMatch(w -> !w.isResting() && fits(w, q.requiredLabels()));
      for (WorkerLoad w : workers) {
        if (!fits(w, q.requiredLabels()) || (someoneAwake && w.isResting())) {
          continue;
        }
        long t = slots.get(w.workerId()).peek();
        if (best == null || t < start) {
          best = w.workerId();
          start = t;
        }
      }
      if (best == null) {
        continue; // no worker could take it; Tray's placement note says why
      }
      waits.put(q.jobId(), start);
      Long run = low ? q.lowMs() : q.highMs();
      PriorityQueue<Long> free = slots.get(best);
      free.poll();
      free.add(run == null ? (low ? start : OPEN) : plus(start, run));
    }
    return waits;
  }

  private static boolean fits(WorkerLoad w, Map<String, String> labels) {
    return labels.entrySet().stream().allMatch(e -> e.getValue().equals(w.labels().get(e.getKey())));
  }

  private static long plus(long a, long b) {
    return a == OPEN || b >= OPEN - a ? OPEN : a + b;
  }
}

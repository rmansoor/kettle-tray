package io.github.rmansoor.tray.jobs.placement;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision.Candidate;
import io.github.rmansoor.tray.registry.WorkerState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The default policy (CWDI-188): the eligible worker with the most headroom.
 *
 * <p>Eligible: {@code ONLINE} (so not draining, stale or pending), not excluded, every required label, and a free slot
 * once jobs dispatched since its last heartbeat are counted. Each eligible worker gets a score from 0 (busy) to 1
 * (idle), a weighted mean of the share of slots free, 1 - load per core and the share of heap free; a part the
 * worker can't report is left out of its mean. Highest score wins; on a tie, the worker that has waited longest
 * since its last dispatch, then the lowest id, so the choice is stable.
 *
 * <p>With the memory a job is expected to need (CWDI-333, an estimate from its pipeline's past runs), eligible workers
 * with room for it come first: heap not used and not reserved for jobs just sent to them. When none has room, the
 * score alone decides; a job is never refused over an estimate.
 */
@Component
public class LeastUsedPlacement implements PlacementPolicy {

  /** Scores closer than this are a tie, so rounding noise doesn't decide. */
  private static final double TIE = 1e-9;
  /** The job's placement column holds 1024 characters. */
  static final int MAX_REASON = 1000;

  private final TrayProperties.Placement weights;

  @Autowired
  public LeastUsedPlacement(TrayProperties props) {
    this(props.placement());
  }

  LeastUsedPlacement(TrayProperties.Placement weights) {
    this.weights = weights;
  }

  @Override
  public PlacementDecision place(
      Map<String, String> requiredLabels, Collection<WorkerLoad> workers, Set<String> excluded) {
    return place(requiredLabels, workers, excluded, null);
  }

  @Override
  public PlacementDecision place(Map<String, String> requiredLabels, Collection<WorkerLoad> workers,
      Set<String> excluded, Long expectedHeapBytes) {
    record Scored(WorkerLoad w, double score) {}
    List<Scored> eligible = new ArrayList<>();
    List<Candidate> refused = new ArrayList<>();
    for (WorkerLoad w : workers) {
      String why = excludedBecause(w, requiredLabels, excluded);
      if (why == null) {
        eligible.add(new Scored(w, score(w)));
      } else {
        refused.add(new Candidate(w.workerId(), null, w.freeSlots(), why));
      }
    }
    eligible.sort(Comparator.comparingDouble(s -> -s.score()));
    // Scores within TIE of the run's best are a tie: waited longest since its last dispatch first, then by id.
    sortNearTies(eligible, Scored::score, Comparator
        .comparing((Scored s) -> s.w().lastDispatchAt(), Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
        .thenComparing(s -> s.w().workerId()));
    refused.sort(Comparator.comparing(Candidate::workerId));

    List<Candidate> candidates = new ArrayList<>();
    eligible.forEach(s -> candidates.add(new Candidate(s.w().workerId(), round(s.score()), s.w().freeSlots(), null)));
    candidates.addAll(refused);

    if (eligible.isEmpty()) {
      return new PlacementDecision(null, cap(noWorkerReason(workers, refused)), candidates);
    }
    WorkerLoad best = eligible.get(0).w();
    String memory = "";
    if (expectedHeapBytes != null && expectedHeapBytes > 0) {
      String need = mb(expectedHeapBytes) + " (estimate)";
      WorkerLoad roomy = eligible.stream().map(Scored::w).filter(w -> hasRoom(w, expectedHeapBytes)).findFirst()
          .orElse(null);
      if (roomy == null) {
        memory = "; no worker has room for the expected " + need + ", so placed by load";
      } else {
        memory = roomy == best ? "; room for the expected " + need
            : "; room for the expected " + need + ", which " + best.workerId() + " lacks";
        best = roomy;
      }
    }
    String reason = best.workerId() + ": " + describe(best) + "; best of " + eligible.size() + " eligible" + memory;
    return new PlacementDecision(best.workerId(), cap(reason), candidates);
  }

  /** A worker that can't report its heap counts as having room: there is nothing to hold against it. */
  static boolean hasRoom(WorkerLoad w, long expectedHeapBytes) {
    Long room = w.heapRoomBytes();
    return room == null || room >= expectedHeapBytes;
  }

  static String mb(long bytes) {
    return "about " + Math.max(1, Math.round(bytes / (1024.0 * 1024.0))) + " MB of memory";
  }

  /** Null when the worker can take the job. */
  static String excludedBecause(WorkerLoad w, Map<String, String> requiredLabels, Set<String> excluded) {
    if (excluded.contains(w.workerId())) {
      return "already refused this job";
    }
    if (w.state() != WorkerState.ONLINE) {
      return w.state().name().toLowerCase(Locale.ROOT);
    }
    for (var label : requiredLabels.entrySet()) {
      if (!label.getValue().equals(w.labels().get(label.getKey()))) {
        return "lacks label " + label.getKey() + "=" + label.getValue();
      }
    }
    if (w.freeSlots() == 0) {
      return w.inFlight() > 0 ? "no free slot (" + w.inFlight() + " just dispatched)" : "no free slot";
    }
    return null;
  }

  double score(WorkerLoad w) {
    double sum = weights.slotsWeight() * ((double) w.freeSlots() / w.slots());
    double weight = weights.slotsWeight();
    Double load = loadPerCore(w);
    if (load != null) {
      sum += weights.loadWeight() * (1 - Math.min(1, load));
      weight += weights.loadWeight();
    }
    Double heap = heapFree(w);
    if (heap != null) {
      sum += weights.heapWeight() * heap;
      weight += weights.heapWeight();
    }
    return weight == 0 ? 0 : sum / weight;
  }

  private static Double loadPerCore(WorkerLoad w) {
    return w.loadAverage() == null || w.loadAverage() < 0 || w.cpuCores() < 1 ? null : w.loadAverage() / w.cpuCores();
  }

  private static Double heapFree(WorkerLoad w) {
    if (w.heapUsedBytes() == null || w.heapMaxBytes() == null || w.heapMaxBytes() <= 0) {
      return null;
    }
    return Math.max(0, 1 - (double) w.heapUsedBytes() / w.heapMaxBytes());
  }

  /** "3 of 4 slots free, load 0.29/core, 62% heap free". */
  static String describe(WorkerLoad w) {
    StringBuilder b = new StringBuilder().append(w.freeSlots()).append(" of ").append(w.slots()).append(" slots free");
    Double load = loadPerCore(w);
    if (load != null) {
      b.append(String.format(Locale.ROOT, ", load %.2f/core", load));
    }
    Double heap = heapFree(w);
    if (heap != null) {
      b.append(String.format(Locale.ROOT, ", %d%% heap free", Math.round(heap * 100)));
    }
    return b.toString();
  }

  private static String noWorkerReason(Collection<WorkerLoad> workers, List<Candidate> refused) {
    if (workers.isEmpty()) {
      return "no worker is registered";
    }
    return "no eligible worker: " + refused.stream()
        .map(c -> c.workerId() + " " + c.excludedBecause())
        .collect(Collectors.joining("; "));
  }

  private static <T> void sortNearTies(
      List<T> sorted, java.util.function.ToDoubleFunction<T> score, Comparator<T> tieBreak) {
    int start = 0;
    while (start < sorted.size()) {
      int end = start + 1;
      while (end < sorted.size() && score.applyAsDouble(sorted.get(start)) - score.applyAsDouble(sorted.get(end)) < TIE) {
        end++;
      }
      sorted.subList(start, end).sort(tieBreak);
      start = end;
    }
  }

  private static double round(double score) {
    return Math.round(score * 10_000) / 10_000.0;
  }

  private static String cap(String s) {
    return s.length() <= MAX_REASON ? s : s.substring(0, MAX_REASON - 1) + "…";
  }
}

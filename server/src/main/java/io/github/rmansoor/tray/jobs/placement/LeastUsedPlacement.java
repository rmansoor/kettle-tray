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
 *
 * <p>A worker resting after failed runs (CWDI-335) is passed over while any other worker could take the job; it is used
 * only when it is the only one. Among eligible workers, those with more of the job's preferred labels (CWDI-335) win
 * before the score and the memory room.
 */
@Component
public class LeastUsedPlacement implements PlacementPolicy {

  /** Scores closer than this are a tie, so rounding noise doesn't decide. */
  private static final double TIE = 1e-9;
  /** The job's placement column holds 1024 characters. */
  static final int MAX_REASON = 1000;
  /** Why a worker that refused this job is left out (CWDI-328 tells it apart from the other reasons). */
  public static final String REFUSED = "already refused this job";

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
    return place(requiredLabels, Map.of(), workers, excluded, expectedHeapBytes);
  }

  @Override
  public PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Collection<WorkerLoad> workers, Set<String> excluded, Long expectedHeapBytes) {
    return place(requiredLabels, preferredLabels, workers, excluded, expectedHeapBytes, Map.of());
  }

  @Override
  public PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Collection<WorkerLoad> workers, Set<String> excluded, Long expectedHeapBytes, Map<String, String> cannot) {
    Map<String, String> preferred = preferredLabels == null ? Map.of() : preferredLabels;
    record Scored(WorkerLoad w, double score, int matches) {}
    // A resting worker (CWDI-335) is passed over while another worker could take the job, busy or not: then the job
    // waits for that one. Only when no other worker could ever take it does a resting one get it.
    boolean someoneAwake = workers.stream().anyMatch(w -> !w.isResting() && couldTake(w, requiredLabels, excluded) && !cannot.containsKey(w.workerId()));
    List<Scored> eligible = new ArrayList<>();
    List<Candidate> refused = new ArrayList<>();
    for (WorkerLoad w : workers) {
      String why = excludedBecause(w, requiredLabels, excluded, cannot);
      if (why == null && w.isResting() && someoneAwake) {
        why = "resting until " + w.restingUntil() + " after failed runs";
      }
      if (why == null) {
        eligible.add(new Scored(w, score(w), matches(w, preferred)));
      } else {
        refused.add(new Candidate(w.workerId(), null, w.freeSlots(), why));
      }
    }
    eligible.sort(Comparator.comparingDouble(s -> -s.score()));
    // Scores within TIE of the run's best are a tie: waited longest since its last dispatch first, then by id.
    sortNearTies(eligible, Scored::score, Comparator
        .comparing((Scored s) -> s.w().lastDispatchAt(), Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
        .thenComparing(s -> s.w().workerId()));
    // More preferred labels win before the score (stable sort: the score order stays within each count).
    eligible.sort(Comparator.comparingInt(s -> -s.matches()));
    refused.sort(Comparator.comparing(Candidate::workerId));

    List<Candidate> candidates = new ArrayList<>();
    eligible.forEach(s -> candidates.add(new Candidate(s.w().workerId(), round(s.score()), s.w().freeSlots(), null)));
    candidates.addAll(refused);

    if (eligible.isEmpty()) {
      return new PlacementDecision(null, cap(noWorkerReason(workers, refused)), candidates);
    }
    int bestMatches = eligible.get(0).matches();
    List<WorkerLoad> top = eligible.stream().filter(s -> s.matches() == bestMatches).map(Scored::w).toList();
    WorkerLoad best = top.get(0);
    String memory = "";
    if (expectedHeapBytes != null && expectedHeapBytes > 0) {
      String need = mb(expectedHeapBytes) + " (estimate)";
      WorkerLoad roomy = top.stream().filter(w -> hasRoom(w, expectedHeapBytes)).findFirst().orElse(null);
      if (roomy == null) {
        memory = "; no worker has room for the expected " + need + ", so placed by load";
      } else {
        memory = roomy == best ? "; room for the expected " + need
            : "; room for the expected " + need + ", which " + best.workerId() + " lacks";
        best = roomy;
      }
    }
    String preference = preferred.isEmpty() ? ""
        : "; has " + bestMatches + " of " + preferred.size() + " preferred labels"
            + (bestMatches == 0 ? "" : " (" + matched(best, preferred) + ")");
    String resting = best.isResting()
        ? "; resting until " + best.restingUntil() + " after failed runs, but no other worker can take it" : "";
    String reason = best.workerId() + ": " + describe(best) + "; best of " + eligible.size() + " eligible" + preference
        + memory + resting;
    return new PlacementDecision(best.workerId(), cap(reason), candidates);
  }

  /** Online, not excluded and every required label: it could take the job, now or once a slot is free. */
  static boolean couldTake(WorkerLoad w, Map<String, String> requiredLabels, Set<String> excluded) {
    return w.state() == WorkerState.ONLINE && !excluded.contains(w.workerId()) && hasLabels(w, requiredLabels);
  }

  static boolean hasLabels(WorkerLoad w, Map<String, String> labels) {
    return labels.entrySet().stream().allMatch(e -> e.getValue().equals(w.labels().get(e.getKey())));
  }

  static int matches(WorkerLoad w, Map<String, String> preferred) {
    return (int) preferred.entrySet().stream().filter(e -> e.getValue().equals(w.labels().get(e.getKey()))).count();
  }

  private static String matched(WorkerLoad w, Map<String, String> preferred) {
    return new java.util.TreeMap<>(preferred).entrySet().stream()
        .filter(e -> e.getValue().equals(w.labels().get(e.getKey())))
        .map(e -> e.getKey() + "=" + e.getValue())
        .collect(Collectors.joining(", "));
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
  static String excludedBecause(WorkerLoad w, Map<String, String> requiredLabels, Set<String> excluded,
      Map<String, String> cannot) {
    if (excluded.contains(w.workerId())) {
      return REFUSED;
    }
    if (w.state() != WorkerState.ONLINE) {
      return w.state().name().toLowerCase(Locale.ROOT);
    }
    for (var label : requiredLabels.entrySet()) {
      if (!label.getValue().equals(w.labels().get(label.getKey()))) {
        return "lacks label " + label.getKey() + "=" + label.getValue();
      }
    }
    if (cannot.containsKey(w.workerId())) {
      return cannot.get(w.workerId());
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

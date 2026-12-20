package io.github.rmansoor.tray.jobs.placement;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/** Picks the worker for a job. Pure: it reads only what it is given, so it is easy to test and to replace. */
public interface PlacementPolicy {

  /**
   * @param requiredLabels the job's labels; a worker must have every one, with the same value
   * @param workers every known worker
   * @param excluded workers this job must not go to (for instance, ones that already refused it)
   */
  default PlacementDecision place(Map<String, String> requiredLabels, Collection<WorkerLoad> workers, Set<String> excluded) {
    return place(requiredLabels, workers, excluded, Map.of());
  }

  /** @param cannot why a worker can't take this job now, by worker id, for reasons the policy doesn't know */
  PlacementDecision place(Map<String, String> requiredLabels, Collection<WorkerLoad> workers, Set<String> excluded,
      Map<String, String> cannot);
}

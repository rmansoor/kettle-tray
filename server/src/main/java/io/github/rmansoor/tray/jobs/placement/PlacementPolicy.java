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
  PlacementDecision place(Map<String, String> requiredLabels, Collection<WorkerLoad> workers, Set<String> excluded);

  /**
   * @param expectedHeapBytes the memory the job is expected to need, from its pipeline's past runs (CWDI-333); null
   *     when unknown. A policy may prefer workers with room for it, but must not refuse a job over it.
   */
  default PlacementDecision place(Map<String, String> requiredLabels, Collection<WorkerLoad> workers,
      Set<String> excluded, Long expectedHeapBytes) {
    return place(requiredLabels, workers, excluded);
  }

  /**
   * @param preferredLabels labels the job would like its worker to have (CWDI-335); never required. A policy may
   *     prefer workers with more of them.
   */
  default PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Collection<WorkerLoad> workers, Set<String> excluded, Long expectedHeapBytes) {
    return place(requiredLabels, workers, excluded, expectedHeapBytes);
  }

  /**
   * @param cannot why a worker can't take this job now, by worker id, for reasons the policy doesn't know (runs of the
   *     Pentaho Server need an approved worker; values need a private link). A policy must never place the job on one
   *     of them; by default they are simply left out.
   */
  default PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Collection<WorkerLoad> workers, Set<String> excluded, Long expectedHeapBytes, Map<String, String> cannot) {
    return place(requiredLabels, preferredLabels,
        workers.stream().filter(w -> cannot == null || !cannot.containsKey(w.workerId())).toList(), excluded,
        expectedHeapBytes);
  }
}

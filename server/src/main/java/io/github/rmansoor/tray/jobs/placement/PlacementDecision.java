package io.github.rmansoor.tray.jobs.placement;

import java.util.List;

/**
 * Where a job should run, and why.
 *
 * @param workerId the chosen worker, null when no worker can take the job now
 * @param reason one line for the job record and the log: why this worker, or why none
 * @param candidates every worker considered, best first; an excluded one says why
 */
public record PlacementDecision(String workerId, String reason, List<Candidate> candidates) {

  public boolean placed() {
    return workerId != null;
  }

  /**
   * @param score 0..1, higher is less used; null when the worker was excluded
   * @param excludedBecause null when the worker is eligible
   */
  public record Candidate(String workerId, Double score, int freeSlots, String excludedBecause) {}
}

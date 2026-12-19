package io.github.rmansoor.tray.jobs.placement;

import io.github.rmansoor.tray.registry.WorkerState;
import java.time.Instant;
import java.util.Map;

/**
 * What placement knows about one worker: its registration, its latest heartbeat, and the jobs Tray dispatched to
 * it since that heartbeat.
 *
 * @param slotsInUse slots busy in the latest heartbeat (0 when there is none yet)
 * @param inFlight jobs the worker hasn't reported yet (CWDI-341): not in {@code slotsInUse}, but already busy
 * @param loadAverage system load from the latest heartbeat, null when the worker can't report it
 * @param heapUsedBytes null when there is no heartbeat yet
 * @param lastDispatchAt when Tray last dispatched a job to it, null if never
 * @param valuesProblem why it can't get a job with parameter or variable values, null when it can
 */
public record WorkerLoad(
    String workerId,
    WorkerState state,
    Map<String, String> labels,
    int slots,
    int slotsInUse,
    int inFlight,
    int cpuCores,
    Double loadAverage,
    Long heapUsedBytes,
    Long heapMaxBytes,
    Instant lastDispatchAt,
    String valuesProblem) {

  public WorkerLoad(String workerId, WorkerState state, Map<String, String> labels, int slots, int slotsInUse, int inFlight,
      int cpuCores, Double loadAverage, Long heapUsedBytes, Long heapMaxBytes, Instant lastDispatchAt) {
    this(workerId, state, labels, slots, slotsInUse, inFlight, cpuCores, loadAverage, heapUsedBytes, heapMaxBytes,
        lastDispatchAt, null);
  }

  public int freeSlots() {
    return Math.max(0, slots - slotsInUse - inFlight);
  }
}

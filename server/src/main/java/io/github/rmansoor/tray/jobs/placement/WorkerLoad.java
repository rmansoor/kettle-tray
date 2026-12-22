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
 * @param reservedHeapBytes memory expected to be taken by the jobs in {@code inFlight} (CWDI-333): not yet in
 *     {@code heapUsedBytes}
 * @param restingUntil the end of the worker's rest after failed runs (CWDI-335), null when it isn't resting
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
    long reservedHeapBytes,
    Instant restingUntil) {

  public WorkerLoad(String workerId, WorkerState state, Map<String, String> labels, int slots, int slotsInUse,
      int inFlight, int cpuCores, Double loadAverage, Long heapUsedBytes, Long heapMaxBytes, Instant lastDispatchAt) {
    this(workerId, state, labels, slots, slotsInUse, inFlight, cpuCores, loadAverage, heapUsedBytes, heapMaxBytes,
        lastDispatchAt, 0);
  }

  public WorkerLoad(String workerId, WorkerState state, Map<String, String> labels, int slots, int slotsInUse,
      int inFlight, int cpuCores, Double loadAverage, Long heapUsedBytes, Long heapMaxBytes, Instant lastDispatchAt,
      long reservedHeapBytes) {
    this(workerId, state, labels, slots, slotsInUse, inFlight, cpuCores, loadAverage, heapUsedBytes, heapMaxBytes,
        lastDispatchAt, reservedHeapBytes, null);
  }

  /** The same worker, resting until {@code until} (null: not resting). */
  public WorkerLoad resting(Instant until) {
    return new WorkerLoad(workerId, state, labels, slots, slotsInUse, inFlight, cpuCores, loadAverage, heapUsedBytes,
        heapMaxBytes, lastDispatchAt, reservedHeapBytes, until);
  }

  public boolean isResting() {
    return restingUntil != null;
  }

  /** Heap not used and not reserved for jobs just sent; null when the worker hasn't reported its heap. */
  public Long heapRoomBytes() {
    if (heapUsedBytes == null || heapMaxBytes == null || heapMaxBytes <= 0) {
      return null;
    }
    return heapMaxBytes - heapUsedBytes - reservedHeapBytes;
  }

  public int freeSlots() {
    return Math.max(0, slots - slotsInUse - inFlight);
  }
}

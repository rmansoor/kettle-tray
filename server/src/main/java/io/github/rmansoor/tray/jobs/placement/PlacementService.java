package io.github.rmansoor.tray.jobs.placement;

import io.github.rmansoor.tray.api.Dtos.Metrics;
import io.github.rmansoor.tray.api.Dtos.WorkerSnapshot;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.ServerRuns;
import io.github.rmansoor.tray.jobs.ValueTransport;
import io.github.rmansoor.tray.jobs.JobRepository.ActiveDispatch;
import io.github.rmansoor.tray.registry.ServerRunApprovals;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRest;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Gathers every worker's load and asks the {@link PlacementPolicy} where a job should go (CWDI-188). */
@Service
public class PlacementService {

  private static final Logger log = LoggerFactory.getLogger(PlacementService.class);
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};

  private final WorkerRepository workers;
  private final JobRepository jobs;
  private final PlacementPolicy policy;
  private final JsonMapper json;
  private final ValueTransport transport;
  private final ServerRuns serverRuns;
  private final WorkerRest rest;

  public PlacementService(WorkerRepository workers, JobRepository jobs, PlacementPolicy policy, JsonMapper json,
      ValueTransport transport, ServerRuns serverRuns, WorkerRest rest) {
    this.serverRuns = serverRuns;
    this.transport = transport;
    this.rest = rest;
    this.workers = workers;
    this.jobs = jobs;
    this.policy = policy;
    this.json = json;
  }

  /**
   * Where this job goes now.
   *
   * @param paused workers that can't take this job for a while, with the reason
   * @param expectedHeapBytes what the job is expected to need (CWDI-333), null when unknown
   */
  @Transactional(readOnly = true)
  public PlacementDecision place(JobRow job, Set<String> excluded, Map<String, String> paused, Long expectedHeapBytes) {
    Map<String, String> cannot = new HashMap<>(paused);
    for (WorkerRow w : workers.findAll()) {
      String why = problem(job, w);
      if (why != null) {
        cannot.put(w.workerId(), why);
      }
    }
    return place(labels(job.requiredLabelsJson()), labels(job.preferredLabelsJson()), excluded, expectedHeapBytes,
        cannot);
  }

  public PlacementDecision place(Map<String, String> requiredLabels, Set<String> excluded) {
    return place(requiredLabels, excluded, null);
  }

  /** @param expectedHeapBytes what the job is expected to need (CWDI-333), null when unknown */
  @Transactional(readOnly = true)
  public PlacementDecision place(Map<String, String> requiredLabels, Set<String> excluded, Long expectedHeapBytes) {
    return place(requiredLabels, Map.of(), excluded, expectedHeapBytes);
  }

  /** @param preferredLabels labels the job would like its worker to have (CWDI-335) */
  @Transactional(readOnly = true)
  public PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Set<String> excluded, Long expectedHeapBytes) {
    return place(requiredLabels, preferredLabels, excluded, expectedHeapBytes, Map.of());
  }

  private PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Set<String> excluded, Long expectedHeapBytes, Map<String, String> cannot) {
    PlacementDecision d = policy.place(requiredLabels, preferredLabels, loads(), excluded, expectedHeapBytes, cannot);
    log.debug("placement {} -> {}", requiredLabels, d.reason());
    return d;
  }

  /** Why this worker can't get this job, beyond labels, state and slots; null when it can. */
  public String problem(JobRow job, WorkerRow w) {
    if (job.server() != null) {
      return serverRuns.problem(w, job.server().kettle());
    }
    if (w.can(ServerRunApprovals.SERVER_RUNS_ONLY)) {
      return ServerRuns.OTHER_JOBS; // it would refuse this job
    }
    boolean hasValues = !labels(job.parametersJson()).isEmpty() || !labels(job.variablesJson()).isEmpty();
    return hasValues ? transport.problem(w.advertisedUrl()) : null;
  }

  /**
   * Every worker's load, with jobs dispatched since its last heartbeat counted as busy slots, and whether it rests
   * after failed runs (CWDI-335).
   */
  @Transactional(readOnly = true)
  public List<WorkerLoad> loads() {
    List<ActiveDispatch> active = jobs.findActiveDispatches();
    Map<String, Instant> lastDispatch = jobs.findLastDispatchByWorker();
    Map<String, Instant> resting = rest.restingNow();
    return workers.findAll().stream()
        .map(w -> load(w, active, lastDispatch.get(w.workerId())).resting(resting.get(w.workerId())))
        .toList();
  }

  private WorkerLoad load(WorkerRow w, List<ActiveDispatch> active, Instant lastDispatchAt) {
    WorkerSnapshot snap = w.snapshotJson() == null ? null : json.readValue(w.snapshotJson(), WorkerSnapshot.class);
    Instant seenAt = snap == null ? null : snap.at();
    // A job the worker hasn't reported yet isn't in any heartbeat's slotsInUse, even one that arrived after it was
    // sent: the worker may have taken its figures before the job came (CWDI-341). Once reported, it is in them; the
    // worker counts a run it is still starting as busy. A reported job sent after the last heartbeat counts too.
    List<ActiveDispatch> unseen = active.stream()
        .filter(a -> a.workerId().equals(w.workerId()))
        .filter(a -> !a.reported() || seenAt == null || a.dispatchedAt() == null || a.dispatchedAt().isAfter(seenAt))
        .toList();
    int inFlight = unseen.size();
    long reserved = unseen.stream().mapToLong(a -> a.expectedHeapBytes() == null ? 0 : a.expectedHeapBytes()).sum();
    Metrics m = snap == null ? null : snap.metrics();
    return new WorkerLoad(
        w.workerId(), w.state(), labels(w.labelsJson()), w.slots(), m == null ? 0 : m.slotsInUse(), inFlight,
        w.cpuCores(), m == null ? null : m.loadAverage(), m == null ? null : m.heapUsedBytes(),
        m == null ? w.maxHeap() : m.heapMaxBytes(), lastDispatchAt, reserved);
  }

  private Map<String, String> labels(String text) {
    return text == null || text.isBlank() ? Map.of() : new TreeMap<>(json.readValue(text, MAP));
  }
}

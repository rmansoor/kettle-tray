package io.github.rmansoor.tray.jobs.placement;

import io.github.rmansoor.tray.api.Dtos.JobPlugin;
import io.github.rmansoor.tray.api.Dtos.WorkerPlugin;
import io.github.rmansoor.tray.jobs.PluginCoverage;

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
import io.github.rmansoor.tray.jobs.LongRuns;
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

  /** Why a worker's last free slots don't take a job that isn't a preview (CWDI-329); {@code Dispatcher.why} reads it as busy. */
  public static final String KEPT_FOR_PREVIEWS = "no free slot (%d kept for previews)";

  private final int previewSlots;
  /** CWDI-366: workers updating their plugins get no new jobs. Null in tests that build this by hand. */
  private io.github.rmansoor.tray.plugins.PluginSync pluginSync;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void pluginSync(io.github.rmansoor.tray.plugins.PluginSync pluginSync) {
    this.pluginSync = pluginSync;
  }

  /** CWDI-652: long runs on workers of their own. Null in tests that build this by hand. */
  private LongRuns longRuns;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void longRuns(LongRuns longRuns) {
    this.longRuns = longRuns;
  }

  /** Whether the job is a long run waiting for a worker for long runs, as none of them is online (CWDI-652). */
  @Transactional(readOnly = true)
  public boolean waitsForLongRunWorker(JobRow job) {
    if (longRuns == null) {
      return false;
    }
    List<WorkerRow> pool = longRuns.pool(workers.findAll());
    return !pool.isEmpty() && !LongRuns.anyOnline(pool)
        && LongRuns.VALUE.equals(LongRuns.required(labels(job.requiredLabelsJson()), longRuns.isLong(job))
            .get(LongRuns.LABEL));
  }

  /** Workers updating their plugins (CWDI-366), as reasons not to place a job on them. */
  private void updating(Map<String, String> cannot) {
    if (pluginSync != null) {
      pluginSync.updating().forEach(id -> cannot.putIfAbsent(id, io.github.rmansoor.tray.plugins.PluginSync.UPDATING));
    }
  }

  @org.springframework.beans.factory.annotation.Autowired
  public PlacementService(WorkerRepository workers, JobRepository jobs, PlacementPolicy policy, JsonMapper json,
      ValueTransport transport, ServerRuns serverRuns, WorkerRest rest,
      io.github.rmansoor.tray.config.TrayProperties props) {
    this(workers, jobs, policy, json, transport, serverRuns, rest, props == null ? 1 : props.dispatch().previewSlots());
  }

  /** Data service scans and plain reads of rows going on now (CWDI-492); each takes a slot on its worker. */
  private io.github.rmansoor.tray.jobs.ActiveScans scans = new io.github.rmansoor.tray.jobs.ActiveScans();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setScans(io.github.rmansoor.tray.jobs.ActiveScans scans) {
    this.scans = scans;
  }

  PlacementService(WorkerRepository workers, JobRepository jobs, PlacementPolicy policy, JsonMapper json,
      ValueTransport transport, ServerRuns serverRuns, WorkerRest rest, int previewSlots) {
    this.previewSlots = previewSlots;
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
    updating(cannot);
    Set<String> forServerRuns = new java.util.HashSet<>();
    List<WorkerRow> all = workers.findAll();
    Map<String, String> required = labels(job.requiredLabelsJson());
    // CWDI-652: with workers for long runs, long runs go only there and the others never do
    List<WorkerRow> longPool = longRuns == null ? List.of() : longRuns.pool(all);
    if (!longPool.isEmpty()) {
      boolean longRun = longRuns.isLong(job);
      required = LongRuns.required(required, longRun);
      if (!LongRuns.VALUE.equals(required.get(LongRuns.LABEL))) {
        longPool.forEach(w -> cannot.putIfAbsent(w.workerId(), LongRuns.KEPT));
      }
    }
    for (WorkerRow w : all) {
      String why = problem(job, w);
      if (why != null) {
        cannot.put(w.workerId(), why);
      }
      if (w.can(ServerRunApprovals.SERVER_RUNS_ONLY)) {
        forServerRuns.add(w.workerId());
      }
    }
    List<WorkerLoad> loads = loads();
    if (!job.preview() && !forServerRuns.isEmpty()) {
      keptForPreviews(loads.stream().filter(l -> forServerRuns.contains(l.workerId())).toList(),
          jobs.findActiveDispatches()).forEach(cannot::putIfAbsent);
    }
    PlacementDecision d = policy.place(required, labels(job.preferredLabelsJson()), loads,
        excluded, expectedHeapBytes, cannot);
    log.debug("placement of {} -> {}", job.jobId(), d.reason());
    return d;
  }

  /**
   * Workers whose free slots are all kept for previews (CWDI-329), with the reason: {@code tray.dispatch.preview-slots}
   * of each worker, less the previews it runs now, and never its last slot for other jobs. Only workers for runs of
   * the Pentaho Server are given: previews come only from there, so other workers keep every slot for their jobs.
   */
  Map<String, String> keptForPreviews(List<WorkerLoad> loads, List<ActiveDispatch> active) {
    Map<String, String> out = new HashMap<>();
    if (previewSlots <= 0) {
      return out;
    }
    Map<String, Long> previews = active.stream().filter(ActiveDispatch::preview)
        .collect(java.util.stream.Collectors.groupingBy(ActiveDispatch::workerId, java.util.stream.Collectors.counting()));
    for (WorkerLoad w : loads) {
      int kept = (int) Math.max(0, Math.min(previewSlots, w.slots() - 1) - previews.getOrDefault(w.workerId(), 0L));
      if (kept > 0 && w.freeSlots() > 0 && w.freeSlots() <= kept) {
        out.put(w.workerId(), KEPT_FOR_PREVIEWS.formatted(kept));
      }
    }
    return out;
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

  /** @param cannot workers that can't take this work, with the reason (CWDI-513: a scan run of the Pentaho Server) */
  @Transactional(readOnly = true)
  public PlacementDecision place(Map<String, String> requiredLabels, Map<String, String> preferredLabels,
      Set<String> excluded, Long expectedHeapBytes, Map<String, String> cannot) {
    Map<String, String> all = new HashMap<>(cannot);
    updating(all);
    PlacementDecision d = policy.place(requiredLabels, preferredLabels, loads(), excluded, expectedHeapBytes, all);
    log.debug("placement {} -> {}", requiredLabels, d.reason());
    return d;
  }

  /** Why this worker can't get this job, beyond labels, state and slots; null when it can. */
  public String problem(JobRow job, WorkerRow w) {
    String why = otherProblem(job, w);
    return why != null ? why : PluginCoverage.reason(missingPlugins(job, w));
  }

  /** The plugins the job needs that this worker lacks (CWDI-365); empty when none or the worker reported none. */
  public List<String> missingPlugins(JobRow job, WorkerRow w) {
    if (job.pluginsJson() == null || w.pluginsJson() == null) {
      return List.of();
    }
    return PluginCoverage.missing(List.of(json.readValue(job.pluginsJson(), JobPlugin[].class)),
        List.of(json.readValue(w.pluginsJson(), WorkerPlugin[].class)));
  }

  private String otherProblem(JobRow job, WorkerRow w) {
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
    // A data service scan isn't a job and isn't in the heartbeat's figures either: it counts here (CWDI-492). The
    // worker counts a scan as a busy slot in its heartbeat too, so a scan reported there may count twice until it
    // ends; erring on busy is the safe side for an interactive slot. Plain reads of rows count the same way.
    int inFlight = unseen.size() + scans.onWorker(w.workerId());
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

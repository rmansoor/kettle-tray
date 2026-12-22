package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.jobs.CarteClient.Outcome;
import io.github.rmansoor.tray.jobs.CarteClient.Refused;
import io.github.rmansoor.tray.jobs.CarteClient.Rejected;
import io.github.rmansoor.tray.jobs.CarteClient.Started;
import io.github.rmansoor.tray.jobs.CarteClient.Unknown;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRest;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends queued jobs to workers (CWDI-189): in queue order, each to the worker {@link PlacementService} picks, through
 * the worker's {@code /kettle/trayRun}. From then on the worker's heartbeat moves the job ({@link JobTracker}).
 *
 * <p>Not transactional on purpose: each state change is one conditional UPDATE, and the call to Carte happens
 * outside any transaction, so a slow worker never holds a database lock.
 */
@Component
public class Dispatcher {

  private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);
  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};
  private static final TypeReference<List<String>> LIST = new TypeReference<>() {};
  /** Jobs looked at per pass; the rest wait for the next pass (every tray.dispatch.interval). */
  static final int BATCH = 50;

  private final JobRepository jobs;
  private final WorkerRepository workers;
  private final PlacementService placement;
  private final CarteClient carte;
  private final RegistryService registry;
  private final Clock clock;
  private final JsonMapper json;
  private final PipelineHistory history;
  private final WorkerRest rest;
  private final FairnessProperties fairness;

  public Dispatcher(JobRepository jobs, WorkerRepository workers, PlacementService placement, CarteClient carte,
      RegistryService registry, Clock clock, JsonMapper json, PipelineHistory history, WorkerRest rest,
      FairnessProperties fairness) {
    this.fairness = fairness == null ? FairnessProperties.defaults() : fairness;
    this.rest = rest;
    this.history = history;
    this.registry = registry;
    this.jobs = jobs;
    this.workers = workers;
    this.placement = placement;
    this.carte = carte;
    this.clock = clock;
    this.json = json;
  }

  /** One pass over the queue; returns how many jobs a worker started. */
  public int dispatchOnce() {
    int started = 0;
    for (JobRow job : jobs.findQueued(BATCH)) {
      try {
        if (dispatch(job)) {
          started++;
        }
      } catch (RuntimeException e) {
        log.error("dispatching job {} failed; it stays queued", job.jobId(), e);
      }
    }
    return started;
  }

  /** True when a worker started the job (or may have: see {@link Unknown}). */
  boolean dispatch(JobRow job) {
    String held = overLimit(job);
    if (held != null) {
      jobs.setWaitingReason(job.jobId(), cap("waiting: " + held));
      return false;
    }
    Set<String> excluded = excluded(job.jobId());
    Expected expected = job.pipelineKey() == null ? null : history.expected(List.of(job.pipelineKey())).get(job.pipelineKey());
    Long expectedHeap = expected == null ? null : expected.heapBytes();
    PlacementDecision d = placement.place(map(job.requiredLabelsJson()), map(job.preferredLabelsJson()), excluded,
        expectedHeap);
    if (!d.placed()) {
      if (!excluded.isEmpty() && onlyRefusalsLeft(d)) {
        String last = job.error() == null ? "" : " Last: " + job.error();
        if (jobs.finish(job.jobId(), JobState.QUEUED, JobState.FAILED, clock.instant(),
            cap("Every worker that could run it refused it." + last))) {
          audit.info("job {} failed: every matching worker refused it", job.jobId());
        }
      } else {
        jobs.setWaitingReason(job.jobId(), cap("waiting: " + d.reason()));
      }
      return false;
    }
    WorkerRow worker = workers.find(d.workerId()).orElse(null);
    if (worker == null) {
      return false; // deregistered between placement and now; the next pass places it again
    }
    Instant now = clock.instant();
    if (!jobs.claim(job.jobId(), worker.workerId(), now, d.reason(), expectedHeap)) {
      return false; // cancelled meanwhile, or another Tray took it
    }
    audit.info("job {} dispatched to {} ({})", job.jobId(), worker.workerId(), d.reason());

    Outcome outcome = carte.start(worker.workerId(), worker.advertisedUrl(), job.jobId(), job.kind(), job.sourceType(), job.sourcePath(),
        job.sourceRepository(), map(job.parametersJson()), map(job.variablesJson()));
    return switch (outcome) {
      case Started s -> {
        jobs.setCarteId(job.jobId(), worker.workerId(), s.carteId());
        if (s.name() != null) {
          jobs.setCarteName(job.jobId(), s.name());
        }
        log.info("job {} started on {} as {}", job.jobId(), worker.workerId(), s.carteId());
        yield true;
      }
      case Unknown u -> {
        log.warn("job {} on {}: {}", job.jobId(), worker.workerId(), u.message());
        yield true;
      }
      case Rejected r -> {
        if (jobs.finish(job.jobId(), JobState.DISPATCHED, JobState.FAILED, clock.instant(), cap(r.message()))) {
          jobs.recordAttempt(job.jobId(), "REJECTED", true, clock.instant(), cap(r.message()));
        }
        audit.info("job {} failed: {} rejected it: {}", job.jobId(), worker.workerId(), r.message());
        yield false;
      }
      case Refused r -> {
        if (r.workerFault()) {
          rest.failed(worker.workerId(), "dispatch", r.message());
        }
        Set<String> more = new LinkedHashSet<>(excluded);
        more.add(worker.workerId());
        backInTheQueue(job, worker.workerId(), more, r.message());
        yield false;
      }
      case CarteClient.ShuttingDown s -> {
        try {
          registry.refusedWhileShuttingDown(worker.workerId(), worker.registeredAt());
        } catch (RuntimeException e) {
          log.error("couldn't note that worker {} is shutting down", worker.workerId(), e); // the job still goes back
        }
        backInTheQueue(job, worker.workerId(), excluded, s.message()); // not excluded: it may take the job once back
        yield false;
      }
    };
  }

  /**
   * Why fair sharing holds the job back now (CWDI-334), or null. Counted fresh for every job, so a job claimed earlier
   * in the same pass counts already.
   */
  String overLimit(JobRow job) {
    int ownerLimit = fairness.maxRunningPerOwner();
    if (ownerLimit > 0) {
      int running = jobs.countActiveOfOwner(job.ownerOrSubmitter());
      if (running >= ownerLimit) {
        return job.ownerOrSubmitter() + " has " + running + " jobs running, the most one owner may have at once ("
            + ownerLimit + ")";
      }
    }
    int projectLimit = fairness.projectLimit(job.project());
    if (projectLimit > 0) {
      int running = jobs.countActiveOfProject(job.project());
      if (running >= projectLimit) {
        return "project " + job.project() + " has " + running + " jobs running, the most it may have at once ("
            + projectLimit + ")";
      }
    }
    return null;
  }

  /** The worker didn't start the job: the try doesn't count, and no {@code excluded} worker is asked again. */
  private void backInTheQueue(JobRow job, String workerId, Set<String> excluded, String message) {
    String why = cap(workerId + ": " + message);
    jobs.recordAttempt(job.jobId(), "REFUSED", false, clock.instant(), cap(message));
    if (jobs.requeue(job.jobId(), workerId, json.writeValueAsString(List.copyOf(excluded)), why)) {
      audit.info("job {} back in the queue: {}", job.jobId(), why);
    }
  }

  /**
   * No worker can take the job, and none ever will without a change: every worker with its labels refused it, and
   * no other is merely busy, draining, stale or pending.
   */
  static boolean onlyRefusalsLeft(PlacementDecision d) {
    return d.candidates().stream()
        .map(PlacementDecision.Candidate::excludedBecause)
        .noneMatch(why -> why != null && (why.startsWith("no free slot") || why.equals("draining")
            || why.equals("stale") || why.equals("pending")));
  }

  private Set<String> excluded(String jobId) {
    String text = jobs.findExcludedWorkers(jobId);
    return text == null || text.isBlank() ? Set.of() : new LinkedHashSet<>(json.readValue(text, LIST));
  }

  private Map<String, String> map(String text) {
    return text == null || text.isBlank() ? Map.of() : new TreeMap<>(json.readValue(text, MAP));
  }

  private static String cap(String s) {
    return s.length() <= 1000 ? s : s.substring(0, 999) + "…";
  }
}

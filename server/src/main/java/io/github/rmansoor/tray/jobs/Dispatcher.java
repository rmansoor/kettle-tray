package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.jobs.CarteClient.Outcome;
import io.github.rmansoor.tray.jobs.CarteClient.Refused;
import io.github.rmansoor.tray.jobs.CarteClient.Rejected;
import io.github.rmansoor.tray.jobs.CarteClient.Started;
import io.github.rmansoor.tray.jobs.CarteClient.Unknown;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.placement.LeastUsedPlacement;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRest;
import java.time.Clock;
import java.time.Duration;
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
  private final Duration refusedRetry;

  public Dispatcher(JobRepository jobs, WorkerRepository workers, PlacementService placement, CarteClient carte,
      RegistryService registry, Clock clock, JsonMapper json, PipelineHistory history, WorkerRest rest,
      FairnessProperties fairness, TrayProperties props) {
    this.refusedRetry = props == null ? TrayProperties.Dispatch.REFUSED_RETRY : props.dispatch().refusedRetry();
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
      jobs.setWaitingReason(job.jobId(), WaitReason.HELD_FAIR_SHARE, cap("waiting: " + held));
      return false;
    }
    Set<String> excluded = excluded(job.jobId());
    if (!excluded.isEmpty() && pauseOver(job.jobId())) {
      // CWDI-328: a refusal isn't for ever. Its cause may be gone (a setting made, a file deployed), so after a pause
      // every worker is asked again.
      jobs.clearExcludedWorkers(job.jobId());
      audit.info("job {}: the workers that refused it may be asked again ({})", job.jobId(), excluded);
      excluded = Set.of();
    }
    Expected expected = job.pipelineKey() == null ? null : history.expected(List.of(job.pipelineKey())).get(job.pipelineKey());
    Long expectedHeap = expected == null ? null : expected.heapBytes();
    PlacementDecision d = placement.place(map(job.requiredLabelsJson()), map(job.preferredLabelsJson()), excluded,
        expectedHeap);
    if (!d.placed()) {
      // CWDI-328: never failed for want of a worker. It waits, says why, and its caller decides how long it may.
      WaitReason why = why(d, job.waitingCode());
      String last = why == WaitReason.WORKERS_REFUSED || why == WaitReason.SETTING_MISSING
          ? (job.error() == null ? "" : "; last refusal: " + job.error() + "; asked again " + human(refusedRetry)
              + " after it")
          : "";
      jobs.setWaitingReason(job.jobId(), why, cap("waiting: " + d.reason() + last));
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
        backInTheQueue(job, worker.workerId(), more, r.message(),
            r.setting() ? WaitReason.SETTING_MISSING : WaitReason.WORKERS_REFUSED);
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

  /**
   * The worker didn't start the job: the try doesn't count, and no {@code excluded} worker is asked again until
   * {@code tray.dispatch.refused-retry} has passed.
   */
  private void backInTheQueue(JobRow job, String workerId, Set<String> excluded, String message) {
    backInTheQueue(job, workerId, excluded, message, WaitReason.WORKERS_REFUSED);
  }

  private void backInTheQueue(JobRow job, String workerId, Set<String> excluded, String message, WaitReason code) {
    String why = cap(workerId + ": " + message);
    jobs.recordAttempt(job.jobId(), "REFUSED", false, clock.instant(), cap(message));
    if (jobs.requeue(job.jobId(), workerId, json.writeValueAsString(List.copyOf(excluded)), why)) {
      jobs.setWaitingReason(job.jobId(), code, cap("waiting: " + why));
      audit.info("job {} back in the queue: {}", job.jobId(), why);
    }
  }

  private boolean pauseOver(String jobId) {
    Instant last = jobs.findLastRefusal(jobId);
    return last == null || !clock.instant().isBefore(last.plus(refusedRetry));
  }

  /**
   * Why no worker takes the job now (CWDI-328). Busy workers come first: one of them takes it soonest. Refusals next,
   * as the last refusal said ({@code lastCode}: a setting, or the worker); then workers without the job's labels;
   * else none is connected.
   */
  static WaitReason why(PlacementDecision d, String lastCode) {
    List<String> because = d.candidates().stream().map(PlacementDecision.Candidate::excludedBecause)
        .filter(w -> w != null).toList();
    if (because.isEmpty()) {
      return WaitReason.NO_WORKER;
    }
    if (because.stream().anyMatch(w -> w.startsWith("no free slot") || w.startsWith("resting"))) {
      return WaitReason.ALL_BUSY;
    }
    if (because.stream().anyMatch(w -> w.equals(LeastUsedPlacement.REFUSED))) {
      return WaitReason.SETTING_MISSING.wire().equals(lastCode) ? WaitReason.SETTING_MISSING : WaitReason.WORKERS_REFUSED;
    }
    if (because.stream().anyMatch(w -> w.startsWith("lacks label"))) {
      return WaitReason.NO_MATCHING_WORKER;
    }
    return WaitReason.NO_WORKER;
  }

  /** "2 minutes", "90 seconds". */
  static String human(Duration d) {
    long s = d.toSeconds();
    return s % 3600 == 0 ? s / 3600 + (s == 3600 ? " hour" : " hours")
        : s % 60 == 0 ? s / 60 + (s == 60 ? " minute" : " minutes") : s + (s == 1 ? " second" : " seconds");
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

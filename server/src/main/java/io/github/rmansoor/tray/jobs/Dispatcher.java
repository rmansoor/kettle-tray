package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.ServerRunProperties;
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
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
  private static final TypeReference<Map<String, Pause>> PAUSES = new TypeReference<>() {};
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
  private final ServerRunProperties servers;

  public Dispatcher(JobRepository jobs, WorkerRepository workers, PlacementService placement, CarteClient carte,
      RegistryService registry, Clock clock, JsonMapper json, ServerRunProperties servers) {
    this.servers = servers;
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
    Set<String> excluded = excluded(job.jobId());
    Map<String, String> parameters = map(job.parametersJson());
    Map<String, String> variables = map(job.variablesJson());
    boolean server = job.server() != null;
    Map<String, Pause> pauses = server ? pauses(job.jobId()) : Map.of();
    Map<String, String> paused = new TreeMap<>();
    pauses.forEach((worker, p) -> {
      if (clock.instant().isBefore(p.until())) {
        paused.put(worker, ServerRuns.PAUSED);
      }
    });
    PlacementDecision d = placement.place(job, excluded, paused);
    if (!d.placed()) {
      if (!excluded.isEmpty() && onlyRefusalsLeft(d)) {
        String last = job.error() == null ? "" : " Last: " + job.error();
        if (jobs.finish(job.jobId(), JobState.QUEUED, JobState.FAILED, clock.instant(),
            Why.of(Why.NO_WORKER_LEFT, cap("Every worker that could run it refused it." + last)))) {
          audit.info("job {} failed: every matching worker refused it", job.jobId());
        }
      } else {
        Instant since = paused.isEmpty() ? null : jobs.findUnreachable(job.jobId()).since();
        jobs.setWaitingReason(job.jobId(), cap("waiting: " + (since == null ? "" : "workers can't reach the Pentaho Server "
            + "since " + since.truncatedTo(ChronoUnit.SECONDS) + "; Tray gives up at "
            + since.plus(servers.giveUpAfter()).truncatedTo(ChronoUnit.SECONDS) + ". ") + d.reason()));
      }
      return false;
    }
    WorkerRow worker = workers.find(d.workerId()).orElse(null);
    if (worker == null) {
      return false; // deregistered between placement and now; the next pass places it again
    }
    if (placement.problem(job, worker) != null) {
      return false; // it registered again since a moment ago; the next pass places the job again
    }
    if (carte.mustWaitFor(worker)) { // not a refusal
      jobs.setWaitingReason(job.jobId(), cap("waiting: " + worker.workerId() + ": " + CarteClient.NOT_HEARD));
      return false;
    }
    Instant now = clock.instant();
    if (!jobs.claim(job.jobId(), worker.workerId(), now, d.reason())) {
      return false; // cancelled meanwhile, or another Tray took it
    }
    audit.info("job {} dispatched to {} ({})", job.jobId(), worker.workerId(), d.reason());

    Outcome outcome = carte.start(worker.workerId(), worker.advertisedUrl(), job.jobId(), job.kind(), job.sourceType(), job.sourcePath(),
        job.sourceRepository(), parameters, variables, server ? new CarteClient.ServerStart(job.server().runId(),
            jobs.find(job.jobId()).orElseThrow().dispatches(), servers.servers().get(job.submittedBy())) : null);
    return switch (outcome) {
      case Started s -> {
        if (!pauses.isEmpty()) {
          jobs.setUnreachable(job.jobId(), null, null);
        }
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
        Why why = Why.of(Why.RUN_REJECTED, cap(r.message()));
        if (jobs.finish(job.jobId(), JobState.DISPATCHED, JobState.FAILED, clock.instant(), why)) {
          jobs.recordAttempt(job.jobId(), "REJECTED", true, clock.instant(), why);
        }
        audit.info("job {} failed: {} rejected it: {}", job.jobId(), worker.workerId(), server ? why.code() : r.message());
        yield false;
      }
      case Refused r -> {
        Set<String> more = new LinkedHashSet<>(excluded);
        more.add(worker.workerId());
        backInTheQueue(job, worker.workerId(), more, Why.RUN_REFUSED, r.message());
        yield false;
      }
      case CarteClient.ServerUnreachable u -> {
        serverUnreachable(job, worker.workerId(), excluded, pauses);
        yield false;
      }
      case CarteClient.ShuttingDown s -> {
        try {
          registry.refusedWhileShuttingDown(worker.workerId(), worker.registeredAt());
        } catch (RuntimeException e) {
          log.error("couldn't note that worker {} is shutting down", worker.workerId(), e); // the job still goes back
        }
        backInTheQueue(job, worker.workerId(), excluded, Why.RUN_REFUSED, s.message()); // not excluded: it may take the job once back
        yield false;
      }
    };
  }

  /**
   * The worker stays out for a while, longer each time, and isn't excluded. When no worker has reached the server for
   * {@code tray.server-runs.give-up-after}, the job fails, instead of being tried for ever.
   */
  private void serverUnreachable(JobRow job, String workerId, Set<String> excluded, Map<String, Pause> pauses) {
    Instant now = clock.instant();
    Instant before = jobs.findUnreachable(job.jobId()).since();
    Instant since = before == null ? now : before;
    Instant end = since.plus(servers.giveUpAfter());
    String message = "the worker couldn't reach the Pentaho Server";
    if (!now.isBefore(end)) {
      Why why = Why.of(Why.SERVER_UNREACHABLE, message);
      if (jobs.finish(job.jobId(), JobState.DISPATCHED, JobState.FAILED, now, why)) {
        jobs.recordAttempt(job.jobId(), "REFUSED", false, now, why);
        audit.info("job {} failed: no worker could reach the Pentaho Server since {}", job.jobId(), since);
      }
      return;
    }
    Map<String, Pause> next = new TreeMap<>(pauses);
    next.put(workerId, Pause.after(pauses.get(workerId), now, end));
    jobs.setUnreachable(job.jobId(), json.writeValueAsString(next), since);
    backInTheQueue(job, workerId, excluded, Why.SERVER_UNREACHABLE, message);
  }

  /** 30 s, then twice as long each time, at most 5 minutes; never past the moment Tray gives up. */
  record Pause(Instant until, int times) {

    static Pause after(Pause last, Instant now, Instant end) {
      int times = last == null ? 1 : last.times() + 1;
      Instant until = now.plusSeconds(Math.min(300, 30L << Math.min(times - 1, 4)));
      return new Pause(until.isBefore(end) ? until : end, times);
    }
  }

  private Map<String, Pause> pauses(String jobId) {
    String text = jobs.findUnreachable(jobId).pausedWorkersJson();
    return text == null ? Map.of() : json.readValue(text, PAUSES);
  }

  /** The worker didn't start the job: the try doesn't count, and no {@code excluded} worker is asked again. */
  private void backInTheQueue(JobRow job, String workerId, Set<String> excluded, String code, String message) {
    String why = cap(workerId + ": " + message);
    jobs.recordAttempt(job.jobId(), "REFUSED", false, clock.instant(), Why.of(code, cap(message)));
    if (jobs.requeue(job.jobId(), workerId, json.writeValueAsString(List.copyOf(excluded)), Why.of(code, why))) {
      audit.info("job {} back in the queue: {}", job.jobId(), job.server() != null ? workerId + ": " + code : why);
    }
  }

  /**
   * No worker can take the job, and none ever will without a change: every worker with its labels refused it, and
   * no other is merely busy, draining, stale, pending, waiting for approval, paused or not safe for the job's values.
   */
  static boolean onlyRefusalsLeft(PlacementDecision d) {
    return d.candidates().stream()
        .map(PlacementDecision.Candidate::excludedBecause)
        .noneMatch(why -> why != null && (why.startsWith("no free slot") || why.equals("draining")
            || why.equals("stale") || why.equals("pending") || why.equals(ValueTransport.PROBLEM)
            || why.equals(ServerRuns.NEEDS_APPROVAL) || why.equals(ServerRuns.PAUSED)));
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

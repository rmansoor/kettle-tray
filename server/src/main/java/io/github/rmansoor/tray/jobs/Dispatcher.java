package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.runs.StreamedLogs;
import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.config.ServerRunProperties;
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
  private final PipelineHistory history;
  private final WorkerRest rest;
  private final FairnessProperties fairness;
  private final Duration refusedRetry;
  /** Workers whose memory was high, and until when they are left alone (CWDI-445). Not kept: a pause is short. */
  private final Map<String, Instant> memoryHighUntil = new java.util.concurrent.ConcurrentHashMap<>();
  /** How a worker left alone for high memory is shown to placement (CWDI-445). */
  static final String MEMORY_HIGH = "its memory is high; it takes no new runs for now";
  /** The memory limit of a job that names none, in MB; 0 for none (CWDI-444). */
  private final int defaultMemoryLimitMb;
  /** Whether workers should stream the logs of the runs they start (CWDI-651). */
  private final StreamedLogs streamed;

  public Dispatcher(JobRepository jobs, WorkerRepository workers, PlacementService placement, CarteClient carte,
      RegistryService registry, Clock clock, JsonMapper json, ServerRunProperties servers, PipelineHistory history,
      WorkerRest rest, FairnessProperties fairness, TrayProperties props, StreamedLogs streamed) {
    this.streamed = streamed;
    this.servers = servers;
    this.refusedRetry = props == null ? TrayProperties.Dispatch.REFUSED_RETRY : props.dispatch().refusedRetry();
    this.defaultMemoryLimitMb = props == null ? 0 : props.runs().memoryLimitMb();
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
    // CWDI-432: each start reads the head of the queue again. Starting a job takes a call to its worker, and the queue
    // moves meanwhile: a job another owner queued now, or the fair turn that a start just gave away, comes next. A
    // snapshot taken once would start the whole batch first. A job tried in this pass isn't tried again in it.
    java.util.Set<String> tried = new java.util.HashSet<>();
    for (int n = 0; n < BATCH; n++) {
      JobRow job = jobs.findQueued(tried.size() + 1).stream()
          .filter(j -> !tried.contains(j.jobId())).findFirst().orElse(null);
      if (job == null) {
        break;
      }
      tried.add(job.jobId());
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

  /** Data service scans running or waiting now (CWDI-492). */
  private ActiveScans scans = new ActiveScans();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setScans(ActiveScans scans) {
    this.scans = scans;
  }

  /** True when a worker started the job (or may have: see {@link Unknown}). */
  boolean dispatch(JobRow job) {
    if (jobs.waitsForReturningWorker(job.jobId())) {
      // CWDI-434: its last attempt was lost on a worker that has just come back; that worker's first heartbeat says
      // whether the run is still going there. Sending the job now could run it twice.
      log.debug("job {} waits for the first heartbeat of the worker it was lost on", job.jobId());
      return false;
    }
    // CWDI-492: a data service scan is interactive, someone's SQL query waits for it. While one waits for a slot,
    // a batch job doesn't take the slot that frees up.
    if (!job.preview() && scans.waitingNow() > 0) {
      jobs.setWaitingReason(job.jobId(), WaitReason.HELD_FAIR_SHARE,
          "waiting: a data service query is waiting for a worker slot");
      return false;
    }
    // CWDI-329: a preview is short and someone waits for it; fair sharing doesn't hold it back.
    String held = job.preview() ? null : overLimit(job);
    if (held != null) {
      jobs.setWaitingReason(job.jobId(), WaitReason.HELD_FAIR_SHARE, cap("waiting: " + held));
      return false;
    }
    Set<String> excluded = excluded(job.jobId());
    if (!excluded.isEmpty() && pauseOver(job.jobId())) {
      // CWDI-328: a refusal isn't for ever. Its cause may be gone (a setting made, a file deployed, a worker
      // approved), so after a pause every worker is asked again.
      jobs.clearExcludedWorkers(job.jobId());
      audit.info("job {}: the workers that refused it may be asked again ({})", job.jobId(), excluded);
      excluded = Set.of();
    }
    Map<String, String> parameters = map(job.parametersJson());
    Map<String, String> variables = map(job.variablesJson());
    boolean server = job.server() != null;
    Map<String, Pause> pauses = server ? pauses(job.jobId()) : Map.of();
    Map<String, String> paused = new TreeMap<>();
    Instant at = clock.instant();
    memoryHighUntil.entrySet().removeIf(e -> !at.isBefore(e.getValue()));
    memoryHighUntil.keySet().forEach(worker -> paused.put(worker, MEMORY_HIGH));
    pauses.forEach((worker, p) -> {
      if (clock.instant().isBefore(p.until())) {
        paused.put(worker, ServerRuns.PAUSED);
      }
    });
    Expected expected = job.pipelineKey() == null ? null : history.expected(List.of(job.pipelineKey())).get(job.pipelineKey());
    Long expectedHeap = expected == null ? null : expected.heapBytes();
    PlacementDecision d = placement.place(job, excluded, paused, expectedHeap);
    if (!d.placed()) {
      // CWDI-328: never failed for want of a worker. It waits, says why, and its caller decides how long it may.
      // Only the code reaches the person who started it; the details, which name workers and settings, are for
      // administrators.
      WaitReason why = placement.waitsForLongRunWorker(job) ? WaitReason.NO_LONG_RUN_WORKER : why(d, job.waitingCode());
      String last = why == WaitReason.WORKERS_REFUSED || why == WaitReason.SETTING_MISSING
          ? (job.error() == null ? "" : "; last refusal: " + job.error() + "; asked again " + human(refusedRetry)
              + " after it")
          : "";
      Instant since = paused.containsValue(ServerRuns.PAUSED) ? jobs.findUnreachable(job.jobId()).since() : null;
      jobs.setWaitingReason(job.jobId(), why, cap("waiting: " + (since == null ? "" : "workers can't reach the Pentaho "
          + "Server since " + since.truncatedTo(ChronoUnit.SECONDS) + "; Tray gives up at "
          + since.plus(servers.giveUpAfter()).truncatedTo(ChronoUnit.SECONDS) + ". ") + d.reason() + last),
          why == WaitReason.MISSING_PLUGINS ? missingPlugins(d) : null);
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
      // Within a heartbeat: like a busy worker, it takes the job soon.
      jobs.setWaitingReason(job.jobId(), WaitReason.ALL_BUSY, cap("waiting: " + worker.workerId() + ": "
          + CarteClient.NOT_HEARD));
      return false;
    }
    Instant now = clock.instant();
    if (!jobs.claim(job.jobId(), worker.workerId(), now, d.reason(), expectedHeap)) {
      return false; // cancelled meanwhile, or another Tray took it
    }
    audit.info("job {} dispatched to {} ({})", job.jobId(), worker.workerId(), d.reason());

    Outcome outcome = carte.start(worker.workerId(), worker.advertisedUrl(), job.jobId(), job.kind(), job.sourceType(), job.sourcePath(),
        job.sourceRepository(), parameters, variables, server ? new CarteClient.ServerStart(job.server().runId(),
            jobs.find(job.jobId()).orElseThrow().dispatches(), servers.servers().get(job.submittedBy())) : null,
        jobs.memoryLimitMb(job.jobId()).orElse(defaultMemoryLimitMb), streamed != null && streamed.wanted() && worker.can(RegistryService.LOG_STREAM));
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
      case CarteClient.CannotStart c -> {
        // CWDI-387: another worker would fail the same way; not the worker's fault, so it isn't rested.
        Why why = Why.of(c.code(), cap(c.message()));
        if (jobs.finish(job.jobId(), JobState.DISPATCHED, JobState.FAILED, clock.instant(), why)) {
          jobs.recordAttempt(job.jobId(), "REJECTED", true, clock.instant(), why);
          if (!c.types().isEmpty()) {
            jobs.setFailedMissing(job.jobId(), c.types()); // CWBA-817: the readers name the connector types
          }
        }
        audit.info("job {} failed: {} can't start it: {}", job.jobId(), worker.workerId(),
            server ? why.code() : c.message());
        yield false;
      }
      case Refused r -> {
        if (r.workerFault()) {
          rest.failed(worker.workerId(), "dispatch", r.message());
        }
        Set<String> more = new LinkedHashSet<>(excluded);
        more.add(worker.workerId());
        backInTheQueue(job, worker.workerId(), more, Why.RUN_REFUSED, r.message(),
            r.setting() ? WaitReason.SETTING_MISSING : WaitReason.WORKERS_REFUSED);
        yield false;
      }
      case CarteClient.ServerUnreachable u -> {
        serverUnreachable(job, worker.workerId(), excluded, pauses);
        yield false;
      }
      case CarteClient.ServerBusy b -> {
        serverBusy(job, worker.workerId(), excluded, pauses, b.retryAfterSeconds());
        yield false;
      }
      case CarteClient.MemoryHigh m -> {
        // CWDI-445: not the worker's fault and not an attempt; it is left alone for a while, for every job.
        memoryHighUntil.put(worker.workerId(), clock.instant().plusSeconds(m.retryAfterSeconds()));
        backInTheQueue(job, worker.workerId(), excluded, Why.MEMORY_HIGH, m.message() + "; asked again in "
            + m.retryAfterSeconds() + " s", WaitReason.MEMORY_HIGH);
        yield false;
      }
      case CarteClient.ShuttingDown s -> {
        try {
          registry.refusedWhileShuttingDown(worker.workerId(), worker.registeredAt());
        } catch (RuntimeException e) {
          log.error("couldn't note that worker {} is shutting down", worker.workerId(), e); // the job still goes back
        }
        backInTheQueue(job, worker.workerId(), excluded, Why.RUN_REFUSED, s.message(), WaitReason.ALL_BUSY); // not excluded: it may take the job once back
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
    backInTheQueue(job, workerId, excluded, Why.SERVER_UNREACHABLE, message, WaitReason.SERVER_UNREACHABLE);
  }

  /**
   * The server was busy (CWDI-435): the worker is asked again after the server's Retry-After, and isn't excluded. Unlike
   * an unreachable server this doesn't start or move the give-up clock, nor make the next pause longer.
   */
  private void serverBusy(JobRow job, String workerId, Set<String> excluded, Map<String, Pause> pauses, int seconds) {
    Instant now = clock.instant();
    Pause last = pauses.get(workerId);
    Map<String, Pause> next = new TreeMap<>(pauses);
    next.put(workerId, new Pause(now.plusSeconds(seconds), last == null ? 0 : last.times()));
    jobs.setUnreachable(job.jobId(), json.writeValueAsString(next), jobs.findUnreachable(job.jobId()).since());
    backInTheQueue(job, workerId, excluded, Why.SERVER_BUSY,
        "the Pentaho Server is busy; the worker is asked again in " + seconds + " s", WaitReason.ALL_BUSY);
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

  /**
   * Why fair sharing holds the job back now (CWDI-334), or null. Counted fresh for every job, so a job claimed earlier
   * in the same pass counts already.
   */
  String overLimit(JobRow job) {
    int ownerLimit = fairness.maxRunningPerOwner();
    if (ownerLimit > 0) {
      int scanning = scans.ofOwner(job.ownerOrSubmitter());
      int running = jobs.countActiveOfOwner(job.ownerOrSubmitter()) + scanning;
      if (running >= ownerLimit) {
        return job.ownerOrSubmitter() + " has " + running + " jobs running" + scansNote(scanning)
            + ", the most one owner may have at once (" + ownerLimit + ")";
      }
    }
    int projectLimit = fairness.projectLimit(job.project());
    if (projectLimit > 0) {
      int scanning = scans.ofProject(job.project());
      int running = jobs.countActiveOfProject(job.project()) + scanning;
      if (running >= projectLimit) {
        return "project " + job.project() + " has " + running + " jobs running" + scansNote(scanning)
            + ", the most it may have at once (" + projectLimit + ")";
      }
    }
    return null;
  }

  /** Data service scans count as running jobs in fair sharing (CWDI-492); the reason says how many there are. */
  private static String scansNote(int scanning) {
    return scanning == 0 ? "" : " (" + scanning + " of them data service scans)";
  }

  /**
   * The worker didn't start the job: the try doesn't count, and no {@code excluded} worker is asked again until
   * {@code tray.dispatch.refused-retry} has passed.
   */
  private void backInTheQueue(JobRow job, String workerId, Set<String> excluded, String code, String message,
      WaitReason waiting) {
    String why = cap(workerId + ": " + message);
    jobs.recordAttempt(job.jobId(), "REFUSED", false, clock.instant(), Why.of(code, cap(message)));
    if (jobs.requeue(job.jobId(), workerId, json.writeValueAsString(List.copyOf(excluded)), Why.of(code, why))) {
      jobs.setWaitingReason(job.jobId(), waiting, cap("waiting: " + why));
      audit.info("job {} back in the queue: {}", job.jobId(), job.server() != null ? workerId + ": " + code : why);
    }
  }

  private boolean pauseOver(String jobId) {
    Instant last = jobs.findLastRefusal(jobId);
    return last == null || !clock.instant().isBefore(last.plus(refusedRetry));
  }

  /**
   * Why no worker takes the job now (CWDI-328). Busy workers come first: one of them takes it soonest. Then workers
   * that couldn't reach the Pentaho Server and are asked again soon; then refusals, as the last refusal said
   * ({@code lastCode}: a setting, or the worker); then workers an administrator has to approve or set up; then workers
   * without the job's labels or Kettle line; else none is connected.
   */
  static WaitReason why(PlacementDecision d, String lastCode) {
    List<String> because = d.candidates().stream().map(PlacementDecision.Candidate::excludedBecause)
        .filter(w -> w != null).toList();
    if (because.isEmpty()) {
      return WaitReason.NO_WORKER;
    }
    // a worker updating its plugins (CWDI-366) is busy for a while, like one with no free slot
    if (because.stream().anyMatch(w -> w.startsWith("no free slot") || w.startsWith("resting")
        || w.equals(io.github.rmansoor.tray.plugins.PluginSync.UPDATING))) {
      return WaitReason.ALL_BUSY;
    }
    if (because.contains(MEMORY_HIGH)) {
      return WaitReason.MEMORY_HIGH;
    }
    if (because.contains(ServerRuns.PAUSED)) {
      return WaitReason.SERVER_UNREACHABLE;
    }
    if (because.contains(LeastUsedPlacement.REFUSED)) {
      return WaitReason.SETTING_MISSING.wire().equals(lastCode) ? WaitReason.SETTING_MISSING : WaitReason.WORKERS_REFUSED;
    }
    if (because.stream().anyMatch(ServerRuns::needsAnAdministrator) || because.contains(ValueTransport.PROBLEM)) {
      return WaitReason.SETTING_MISSING;
    }
    // CWDI-365: workers that could run it lack plugins; more useful to know than which labels the others lack.
    if (because.stream().anyMatch(w -> w.startsWith(PluginCoverage.MISSING))) {
      return WaitReason.MISSING_PLUGINS;
    }
    if (because.stream().anyMatch(w -> w.startsWith("lacks label") || w.startsWith(ServerRuns.OTHER_KETTLE)
        || w.equals(ServerRuns.OTHER_JOBS))) {
      return WaitReason.NO_MATCHING_WORKER;
    }
    return WaitReason.NO_WORKER;
  }

  /**
   * The plugins the job waits for (CWDI-365): those of the worker that lacks the fewest, so that installing them lets
   * the job run; on a tie, the first worker by id.
   */
  static List<String> missingPlugins(PlacementDecision d) {
    return d.candidates().stream().map(c -> PluginCoverage.idsIn(c.excludedBecause())).filter(m -> m != null)
        .min(java.util.Comparator.comparingInt(List::size)).orElse(List.of());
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

package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos;
import io.github.rmansoor.tray.api.Dtos.Assignment;
import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.api.Dtos.ExpectedWait;
import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.api.Dtos.JobAttempt;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.api.Dtos.PlacementPreview;
import io.github.rmansoor.tray.config.ServerRunProperties;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.JobRepository.ServerPart;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RunKeys;
import io.github.rmansoor.tray.registry.ServerRunApprovals;
import io.github.rmansoor.tray.registry.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Submitting, reading and cancelling jobs (CWDI-187). Placement and dispatch come with CWDI-188 and CWDI-189. */
@Service
public class JobService {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {};

  private static final Pattern RUN_ID = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
  static final int DEFAULT_PRIORITY = 5;

  private final JobRepository repo;
  private final Clock clock;
  private final JsonMapper json;
  private final PlacementService placement;
  private final WorkerRepository workers;
  private final CarteClient carte;
  private final TransactionTemplate tx;
  private final ServerRunProperties servers;
  private final ServerRunApprovals approvals;
  private final TrayProperties props;
  private final io.github.rmansoor.tray.events.RunEventBuffer eventBuffer;
  private final PipelineHistory history;

  private final FairnessProperties fairness;

  private final SourceRules sources;

  public JobService(JobRepository repo, Clock clock, JsonMapper json, PlacementService placement,
      WorkerRepository workers, CarteClient carte, TransactionTemplate tx,
      io.github.rmansoor.tray.events.RunEventBuffer eventBuffer, ServerRunProperties servers, ServerRunApprovals approvals,
      TrayProperties props, PipelineHistory history, FairnessProperties fairness, SourceRules sources) {
    this.approvals = approvals;
    this.props = props;
    this.servers = servers;
    this.sources = sources == null ? SourceRules.builtIn() : sources;
    if (this.sources.on()) {
      audit.info("allowed folders are on for {}", this.sources.allowed().keySet());
    }
    this.fairness = fairness == null ? FairnessProperties.defaults() : fairness;
    this.history = history;
    this.placement = placement;
    this.workers = workers;
    this.carte = carte;
    this.tx = tx;
    this.repo = repo;
    this.clock = clock;
    this.json = json;
    this.eventBuffer = eventBuffer;
  }

  /** @param created false when the submitter had queued this run id before: the job is that first one */
  public record Submitted(Job job, boolean created) {}

  /**
   * Queues a job. One with a run id only once: a submitter that got no answer can send the same again. Not one
   * transaction on purpose: when two of them arrive together, the second insert fails, and the first job is the answer.
   */
  public Submitted submit(JobSubmission s, String submittedBy) {
    SubmissionRules.Checked checked = SubmissionRules.check(s.source(), s.parameters(), s.variables(),
        s.requiredLabels(), s.preferredLabels(), sources, submittedBy);
    Map<String, String> parameters = checked.parameters();
    Map<String, String> variables = checked.variables();
    Map<String, String> labels = checked.requiredLabels();
    Map<String, String> preferred = checked.preferredLabels();
    ServerPart server = serverPart(s, submittedBy);
    String name = s.name() == null || s.name().isBlank() ? defaultName(s.source().path()) : s.name().trim();
    // CWDI-334: only a caller with the submit-on-behalf right may say whom a job is for; anyone else's job is theirs.
    boolean named = trimmed(s.owner()) != null || trimmed(s.project()) != null;
    boolean onBehalf = named && fairness.mayActFor(submittedBy);
    if (named && !onBehalf) {
      audit.info("{} named owner '{}' and project '{}' without the right to submit on behalf of others; ignored, "
          + "the job counts as {}'s", submittedBy, cutForLog(s.owner()), cutForLog(s.project()), submittedBy);
    }
    boolean preview = Boolean.TRUE.equals(s.preview());
    Integer timeout = preview ? previewTimeout(s.timeoutSeconds()) : s.timeoutSeconds();
    JobRow row = new JobRow(
        UUID.randomUUID().toString(), 0, JobState.QUEUED, s.kind(), name, s.source().type(), s.source().path(),
        blankToNull(s.source().repository()), json.writeValueAsString(parameters), json.writeValueAsString(variables),
        json.writeValueAsString(labels), s.priority() == null ? DEFAULT_PRIORITY : s.priority(), timeout,
        s.maxAttempts() == null ? 1 : s.maxAttempts(), 0, clock.instant(), submittedBy, null, null, null, null, null,
        null, null, null, null, null, preferred.isEmpty() ? null : json.writeValueAsString(preferred),
        onBehalf ? trimmed(s.owner()) : null, onBehalf ? trimmed(s.project()) : null, null, 0, server, preview,
        s.plugins() == null || s.plugins().isEmpty() ? null : json.writeValueAsString(s.plugins()), null,
        Boolean.TRUE.equals(s.longRun()));
    JobRow first = server == null ? null : repo.findByRunId(submittedBy, server.runId()).orElse(null);
    if (first == null) {
      try {
        repo.insert(row);
        if (s.memoryLimitMb() != null) {
          repo.setMemoryLimit(row.jobId(), s.memoryLimitMb()); // CWDI-444
        }
        if (row.longRun()) {
          repo.setLongRun(row.jobId()); // CWDI-652
        }
      } catch (DuplicateKeyException race) {
        first = server == null ? null : repo.findByRunId(submittedBy, server.runId()).orElse(null);
        if (first == null) {
          throw race;
        }
      }
    }
    if (first != null) {
      if (!sameRun(first, row)) {
        throw new ApiException(HttpStatus.CONFLICT, "run_id_used",
            "The run id " + server.runId() + " already belongs to another run.");
      }
      return new Submitted(toJob(first), false);
    }
    history.assign(row.jobId(), row.kind(), row.sourceType(), row.sourceRepository(), row.sourcePath(),
        blankToNull(s.source().id()));
    audit.info("job {} queued: {} {} '{}' by {}{}", row.jobId(), row.kind(), oneLine(row.sourcePath()), oneLine(row.name()),
        submittedBy, server == null ? "" : " run=" + server.runId() + " for=" + oneLine(server.requestedBy()));
    return new Submitted(toJob(repo.find(row.jobId()).orElseThrow()), true);
  }

  /**
   * A preview's timeout (CWDI-329): previews go first and aren't held back by fair sharing, so they are kept short.
   * Without one it gets {@code tray.dispatch.preview-max-seconds}; asking for more is refused, not quietly cut.
   */
  private Integer previewTimeout(Integer asked) {
    int max = props.dispatch().previewMaxSeconds();
    if (asked == null) {
      return max;
    }
    if (asked > max) {
      throw invalid("a preview may run at most " + max + " seconds here (tray.dispatch.preview-max-seconds)");
    }
    return asked;
  }

  /** The part only a run of the Pentaho Server has, checked; null for every other source, which can't have it. */
  private ServerPart serverPart(JobSubmission s, String submittedBy) {
    JobSource source = s.source();
    if (!ServerRuns.SOURCE.equals(source.type())) {
      if (s.runId() != null || source.kettle() != null || s.needsAllSteps() != null || s.requestedBy() != null
          || s.origin() != null || s.preview() != null) {
        throw invalid("runId, source.kettle, needsAllSteps, requestedBy, origin and preview are only for a server source");
      }
      return null;
    }
    if (s.runId() == null || source.kettle() == null || s.requestedBy() == null || s.requestedBy().isBlank()) {
      throw invalid("runId, source.kettle and requestedBy are required for a server source");
    }
    if (source.repository() != null) {
      throw invalid("a server source has no source.repository");
    }
    if (s.parameters() != null && !s.parameters().isEmpty() || s.variables() != null && !s.variables().isEmpty()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "values_not_allowed", "A server source has no parameters or "
          + "variables here: the worker gets them from the Pentaho Server.");
    }
    if (!servers.servers().containsKey(submittedBy)) {
      throw new ApiException(HttpStatus.CONFLICT, "server_unknown", "Tray doesn't know where workers find the runs of "
          + submittedBy + ": set tray.server-runs.servers." + submittedBy + ".");
    }
    return new ServerPart(s.runId().toLowerCase(Locale.ROOT), source.kettle(), !Boolean.FALSE.equals(s.needsAllSteps()),
        s.requestedBy(), blankToNull(s.origin()));
  }

  private boolean sameRun(JobRow a, JobRow b) {
    return a.kind().equals(b.kind()) && a.name().equals(b.name()) && a.sourcePath().equals(b.sourcePath())
        && a.server().equals(b.server()) && a.priority() == b.priority() && a.maxAttempts() == b.maxAttempts()
        && Objects.equals(a.timeoutSeconds(), b.timeoutSeconds()) && a.preview() == b.preview()
        && readMap(a.requiredLabelsJson()).equals(readMap(b.requiredLabelsJson()));
  }

  private static String oneLine(String s) {
    return s.replaceAll("\\p{Cntrl}", "?");
  }

  /** A submitter only has its own jobs. Any other is answered like one that doesn't exist, so ids can't be probed. */
  @Transactional(readOnly = true)
  public void requireOwn(String requestedId, String submitter) {
    if (!repo.find(checkId(requestedId)).orElseThrow(() -> unknownJob(requestedId)).submittedBy().equals(submitter)) {
      throw unknownJob(requestedId);
    }
  }

  /** Scan runs of the Pentaho Server going on now (CWDI-513); absent in tests that build this by hand. */
  private ActiveScans scans;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void scans(ActiveScans scans) {
    this.scans = scans;
  }

  /**
   * A submitter's own run, by the id it gave it. With the run's worker, dispatch number and keys while a worker has it:
   * the server needs them to answer that worker, which may ask before the server has Tray's answer to the submit.
   */
  @Transactional(readOnly = true)
  public Job getByRunId(String runId, String submitter) {
    JobRow j = RUN_ID.matcher(runId).matches()
        ? repo.findByRunId(submitter, runId.toLowerCase(Locale.ROOT)).orElse(null) : null;
    if (j == null && scans != null && RUN_ID.matcher(runId).matches()) {
      // A scan run (CWDI-513) is no job: it is known only while its rows flow.
      var scan = scans.serverScan(submitter, runId.toLowerCase(Locale.ROOT));
      if (scan.isPresent()) {
        return scan.get().job();
      }
    }
    if (j == null) {
      throw new ApiException(HttpStatus.NOT_FOUND, "unknown_run", "No such run.");
    }
    return toJob(j, expected(List.of(j)), j.state() == JobState.QUEUED ? forecast() : Map.of(), assignment(j));
  }

  private Assignment assignment(JobRow j) {
    if (j.state() != JobState.DISPATCHED && j.state() != JobState.RUNNING) {
      return null;
    }
    RunKeys.Pair keys = workers.find(j.workerId())
        .map(w -> approvals.approvedKeys(w, repo.findRunKeysFingerprint(j.jobId()))).orElse(null);
    return keys == null ? null : new Assignment(j.workerId(), j.dispatches(), keys.enc(), keys.sig());
  }

  /** As {@link #requireOwn}, and only a run of the Pentaho Server: logs of every other job are for administrators. */
  @Transactional(readOnly = true)
  public void requireOwnServerRun(String requestedId, String submitter) {
    JobRow j = repo.find(checkId(requestedId)).orElseThrow(() -> unknownJob(requestedId));
    if (!j.submittedBy().equals(submitter) || j.server() == null) {
      throw unknownJob(requestedId);
    }
  }

  @Transactional(readOnly = true)
  public Job get(String jobId) {
    JobRow j = repo.find(checkId(jobId)).orElseThrow(() -> unknownJob(jobId));
    return toJob(j, expected(List.of(j)), j.state() == JobState.QUEUED ? forecast() : Map.of());
  }

  @Transactional(readOnly = true)
  public List<Job> list(Collection<JobState> states, int limit) {
    if (limit < 1 || limit > 500) {
      throw invalid("limit must be 1-500");
    }
    List<JobRow> rows = repo.list(states == null ? List.of() : states, limit);
    Map<String, Expected> expected = expected(rows);
    // One pass over the whole queue for every listed job, however many are queued (CWDI-336)
    Map<String, WaitForecast.Wait> waits = rows.stream().anyMatch(j -> j.state() == JobState.QUEUED) ? forecast() : Map.of();
    return rows.stream().map(j -> toJob(j, expected, waits)).toList();
  }

  /**
   * Cancels a job that hasn't ended. A queued one simply leaves the queue; one a worker holds is marked CANCELLED
   * first, so its run reports can't move it any more, and then Tray asks Carte to stop the run (CWDI-190). Not one
   * transaction on purpose: the call to Carte must not hold a database lock.
   */
  public Job cancel(String requestedId, String actor) {
    String jobId = checkId(requestedId);
    JobRow j = repo.find(jobId).orElseThrow(() -> unknownJob(jobId));
    Instant now = clock.instant();
    String why = "cancelled by " + actor;
    Why reason = Why.of(Why.CANCELLED, why);
    switch (j.state()) {
      case QUEUED -> {
        if (!repo.compareAndSetState(jobId, JobState.QUEUED, JobState.CANCELLED, now, reason)) {
          return cancel(requestedId, actor); // dispatched meanwhile: cancel it there
        }
        audit.info("job {} cancelled by {}", jobId, actor);
        eventBuffer.finalise(jobId, "cancelled", why);
      }
      case DISPATCHED, RUNNING -> {
        if (workers.find(j.workerId()).map(carte::mustWaitFor).orElse(false)) {
          throw ApiException.tryAgain(CarteClient.NOT_HEARD + ". Try again in a few seconds.",
              props.heartbeatSeconds()); // or the run would go on
        }
        Boolean ended = tx.execute(status -> {
          boolean ok = repo.endActive(jobId, j.state(), j.workerId(), JobState.CANCELLED, now, reason);
          if (ok) {
            repo.recordAttempt(jobId, "CANCELLED", true, now, reason);
          }
          return ok;
        });
        if (!Boolean.TRUE.equals(ended)) {
          return cancel(requestedId, actor); // it moved meanwhile: look again
        }
        eventBuffer.finalise(jobId, "cancelled", why);
        String problem = workers.find(j.workerId())
            .map(w -> carte.stop(w.workerId(), w.advertisedUrl(), j.kind(), repo.findCarteName(jobId), j.carteId()))
            .orElse("the worker is gone");
        audit.info("job {} cancelled by {} on {}; {}", jobId, actor, j.workerId(),
            problem == null ? "Carte stopped the run" : problem);
      }
      case CANCELLED -> { } // sent again: there is nothing left to do
      default -> throw ApiException.invalidState("Job " + jobId + " is " + j.state() + "; it has already ended.");
    }
    return toJob(repo.find(jobId).orElseThrow());
  }

  /** Every time the job was sent to a worker, oldest first. */
  @Transactional(readOnly = true)
  public List<JobAttempt> attempts(String requestedId) {
    String jobId = checkId(requestedId);
    repo.find(jobId).orElseThrow(() -> unknownJob(jobId));
    return repo.findAttempts(jobId).stream()
        .map(a -> new JobAttempt(a.attempt(), a.dispatch(), a.counted(), a.workerId(), a.carteId(), a.dispatchedAt(),
            a.startedAt(), a.endedAt(), a.outcome(), a.error(), a.errorCode()))
        .toList();
  }

  /** Where a queued job would run now, without dispatching it. */
  @Transactional(readOnly = true)
  public PlacementPreview previewPlacement(String requestedId) {
    String jobId = checkId(requestedId);
    JobRow j = repo.find(jobId).orElseThrow(() -> unknownJob(jobId));
    if (j.state() != JobState.QUEUED) {
      throw ApiException.invalidState("Job " + jobId + " is " + j.state() + "; only a QUEUED job has a placement to preview.");
    }
    Expected e = expected(List.of(j)).get(j.pipelineKey());
    PlacementDecision d = placement.place(j, Set.of(), Map.of(), e == null ? null : e.heapBytes());
    return new PlacementPreview(jobId, d.workerId(), d.reason(), d.candidates());
  }

  @Transactional(readOnly = true)
  public int queueDepth() {
    return repo.countInState(JobState.QUEUED);
  }

  Job toJob(JobRow j) {
    return toJob(j, expected(List.of(j)), Map.of(), null);
  }

  /** Queued jobs past this many get no forecast of their wait. */
  static final int MAX_FORECAST = 500;

  /**
   * Each queued job's probable wait, from one pass over the queue (CWDI-336): the runs workers hold, with what is
   * left of their expected time, then the first {@link #MAX_FORECAST} queued jobs in dispatch order.
   */
  private Map<String, WaitForecast.Wait> forecast() {
    List<JobRow> queued = repo.findQueued(MAX_FORECAST);
    List<JobRow> active = repo.findActive();
    List<JobRow> all = new java.util.ArrayList<>(queued);
    all.addAll(active);
    Map<String, Expected> expected = expected(all);
    Instant now = clock.instant();
    List<WaitForecast.Held> held = active.stream()
        .filter(j -> j.workerId() != null)
        .map(j -> {
          Expected e = j.pipelineKey() == null ? null : expected.get(j.pipelineKey());
          Instant from = j.startedAt() != null ? j.startedAt() : j.dispatchedAt() != null ? j.dispatchedAt() : now;
          long elapsed = Math.max(0, java.time.Duration.between(from, now).toMillis());
          return new WaitForecast.Held(j.workerId(), e == null ? null : e.durationMs() - elapsed,
              e == null ? null : e.p90DurationMs() - elapsed);
        })
        .toList();
    List<WaitForecast.Queued> queue = queued.stream()
        .map(j -> {
          Expected e = j.pipelineKey() == null ? null : expected.get(j.pipelineKey());
          return new WaitForecast.Queued(j.jobId(), readMap(j.requiredLabelsJson()), e == null ? null : e.durationMs(),
              e == null ? null : e.p90DurationMs());
        })
        .toList();
    return WaitForecast.forecast(placement.loads(), held, queue);
  }

  /** What each job's pipeline is expected to take, from its past runs (CWDI-333). */
  private Map<String, Expected> expected(List<JobRow> rows) {
    return history.expected(rows.stream().map(JobRow::pipelineKey).filter(k -> k != null).toList());
  }

  Job toJob(JobRow j, Map<String, Expected> expected, Map<String, WaitForecast.Wait> waits) {
    return toJob(j, expected, waits, null);
  }

  /** @param assignment only for the submitter of a server run, from {@link #getByRunId} */
  Job toJob(JobRow j, Map<String, Expected> expected, Map<String, WaitForecast.Wait> waits, Assignment assignment) {
    ServerPart sp = j.server();
    // No forecast while no worker has the plugins it needs (CWDI-365): the forecast knows labels only.
    WaitForecast.Wait w = j.state() == JobState.QUEUED && !WaitReason.MISSING_PLUGINS.wire().equals(j.waitingCode())
        ? waits.get(j.jobId()) : null;
    return new Job(
        j.jobId(), j.state(), j.kind(), j.name(),
        new JobSource(j.sourceType(), j.sourcePath(), j.sourceRepository(), j.sourceId(), sp == null ? null : sp.kettle()),
        List.copyOf(readMap(j.parametersJson()).keySet()), List.copyOf(readMap(j.variablesJson()).keySet()),
        readMap(j.requiredLabelsJson()), j.priority(), j.timeoutSeconds(), j.maxAttempts(), j.attempts(),
        j.submittedAt(), j.submittedBy(), j.workerId(), j.carteId(), j.dispatchedAt(), j.startedAt(), j.endedAt(),
        j.placement(), j.error(), j.errorCode(), j.pipelineKey() == null ? null : expected.get(j.pipelineKey()),
        w == null ? null : new ExpectedWait(w.lowMs(), w.highMs(), w.unknownAhead(), "estimate"),
        readMap(j.preferredLabelsJson()), j.ownerOrSubmitter(), j.project(),
        j.state() == JobState.QUEUED ? j.waitingCode() : null, sp == null ? null : sp.runId(),
        sp == null ? null : sp.needsAllSteps(), sp == null ? null : sp.requestedBy(), sp == null ? null : sp.origin(),
        assignment, j.preview() ? Boolean.TRUE : null, plugins(j.pluginsJson()),
        j.state() == JobState.QUEUED || j.state() == JobState.FAILED ? strings(j.missingPluginsJson()) : null,
        j.longRun() ? Boolean.TRUE : null);
  }

  private List<Dtos.JobPlugin> plugins(String text) {
    return text == null || text.isBlank() ? null : List.of(json.readValue(text, Dtos.JobPlugin[].class));
  }

  private List<String> strings(String text) {
    return text == null || text.isBlank() ? null : List.of(json.readValue(text, String[].class));
  }

    Map<String, String> readMap(String text) {
    return text == null || text.isBlank() ? Map.of() : new TreeMap<>(json.readValue(text, MAP));
  }

  /** "/etl/load_dw.kjb" -> "load_dw"; a repository path keeps its last segment. */
  static String defaultName(String path) {
    String p = path.replaceAll("[/\\\\]+$", "");
    String last = p.substring(Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\')) + 1);
    String base = last.replaceFirst("(?i)\\.(ktr|kjb)$", "");
    return base.isBlank() ? path : base.length() > 255 ? base.substring(0, 255) : base;
  }

  /** Job ids are UUIDs; anything else can't be a job, so it's a 404 without touching the database. */
  private static String checkId(String jobId) {
    String canonical;
    try {
      canonical = UUID.fromString(jobId).toString();
    } catch (IllegalArgumentException | NullPointerException e) {
      throw unknownJob(jobId);
    }
    if (!canonical.equalsIgnoreCase(jobId)) {
      throw unknownJob(jobId); // UUID.fromString accepts short forms like 1-1-1-1-1
    }
    return canonical;
  }

  private static String cutForLog(String s) {
    if (s == null) {
      return "";
    }
    String t = s.replaceAll("[\\r\\n\\t]", " ").trim();
    return t.length() <= 128 ? t : t.substring(0, 127) + "…";
  }

  private static String trimmed(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  static ApiException unknownJob(String jobId) {
    return new ApiException(HttpStatus.NOT_FOUND, "unknown_job", "No job " + jobId + ".");
  }

  private static ApiException invalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", message);
  }
}

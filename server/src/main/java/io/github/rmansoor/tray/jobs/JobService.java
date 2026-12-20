package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Assignment;
import io.github.rmansoor.tray.api.Dtos.Job;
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

  /** Parameter and variable names, as in the contract's NamedValues. */
  static final Pattern NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,127}$");
  private static final Pattern RUN_ID = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
  static final int MAX_NAMED_VALUES = 100;
  static final int MAX_VALUE_LENGTH = 4096;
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

  public JobService(JobRepository repo, Clock clock, JsonMapper json, PlacementService placement,
      WorkerRepository workers, CarteClient carte, TransactionTemplate tx,
      io.github.rmansoor.tray.events.RunEventBuffer eventBuffer, ServerRunProperties servers, ServerRunApprovals approvals,
      TrayProperties props) {
    this.approvals = approvals;
    this.props = props;
    this.servers = servers;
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
    Map<String, String> parameters = checkNamedValues("parameters", s.parameters());
    Map<String, String> variables = checkNamedValues("variables", s.variables());
    Map<String, String> labels = s.requiredLabels() == null ? Map.of() : new TreeMap<>(s.requiredLabels());
    if (labels.size() > MAX_NAMED_VALUES) {
      throw invalid("requiredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    if ("repository".equals(s.source().type()) && (s.source().repository() == null || s.source().repository().isBlank())) {
      throw invalid("source.repository is required for a repository source");
    }
    ServerPart server = serverPart(s, submittedBy);
    String name = s.name() == null || s.name().isBlank() ? defaultName(s.source().path()) : s.name().trim();
    JobRow row = new JobRow(
        UUID.randomUUID().toString(), 0, JobState.QUEUED, s.kind(), name, s.source().type(), s.source().path(),
        blankToNull(s.source().repository()), json.writeValueAsString(parameters), json.writeValueAsString(variables),
        json.writeValueAsString(labels), s.priority() == null ? DEFAULT_PRIORITY : s.priority(), s.timeoutSeconds(),
        s.maxAttempts() == null ? 1 : s.maxAttempts(), 0, clock.instant(), submittedBy, null, null, null, null, null,
        null, null, null, 0, server);
    JobRow first = server == null ? null : repo.findByRunId(submittedBy, server.runId()).orElse(null);
    if (first == null) {
      try {
        repo.insert(row);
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
    audit.info("job {} queued: {} {} '{}' by {}{}", row.jobId(), row.kind(), oneLine(row.sourcePath()), oneLine(row.name()),
        submittedBy, server == null ? "" : " run=" + server.runId() + " for=" + oneLine(server.requestedBy()));
    return new Submitted(toJob(repo.find(row.jobId()).orElseThrow()), true);
  }

  /** The part only a run of the Pentaho Server has, checked; null for every other source, which can't have it. */
  private ServerPart serverPart(JobSubmission s, String submittedBy) {
    JobSource source = s.source();
    if (!ServerRuns.SOURCE.equals(source.type())) {
      if (s.runId() != null || source.kettle() != null || s.needsAllSteps() != null || s.requestedBy() != null
          || s.origin() != null) {
        throw invalid("runId, source.kettle, needsAllSteps, requestedBy and origin are only for a server source");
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
        && Objects.equals(a.timeoutSeconds(), b.timeoutSeconds())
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

  /**
   * A submitter's own run, by the id it gave it. With the run's worker, dispatch number and keys while a worker has it:
   * the server needs them to answer that worker, which may ask before the server has Tray's answer to the submit.
   */
  @Transactional(readOnly = true)
  public Job getByRunId(String runId, String submitter) {
    JobRow j = RUN_ID.matcher(runId).matches()
        ? repo.findByRunId(submitter, runId.toLowerCase(Locale.ROOT)).orElse(null) : null;
    if (j == null) {
      throw new ApiException(HttpStatus.NOT_FOUND, "unknown_run", "No such run.");
    }
    return toJob(j, assignment(j));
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
    return toJob(repo.find(checkId(jobId)).orElseThrow(() -> unknownJob(jobId)));
  }

  @Transactional(readOnly = true)
  public List<Job> list(Collection<JobState> states, int limit) {
    if (limit < 1 || limit > 500) {
      throw invalid("limit must be 1-500");
    }
    return repo.list(states == null ? List.of() : states, limit).stream().map(this::toJob).toList();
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
    PlacementDecision d = placement.place(j, Set.of(), Map.of());
    return new PlacementPreview(jobId, d.workerId(), d.reason(), d.candidates());
  }

  @Transactional(readOnly = true)
  public int queueDepth() {
    return repo.countInState(JobState.QUEUED);
  }

  Job toJob(JobRow j) {
    return toJob(j, null);
  }

  private Job toJob(JobRow j, Assignment assignment) {
    ServerPart sp = j.server();
    return new Job(
        j.jobId(), j.state(), j.kind(), j.name(), new JobSource(j.sourceType(), j.sourcePath(), j.sourceRepository(),
            sp == null ? null : sp.kettle()),
        List.copyOf(readMap(j.parametersJson()).keySet()), List.copyOf(readMap(j.variablesJson()).keySet()),
        readMap(j.requiredLabelsJson()), j.priority(), j.timeoutSeconds(), j.maxAttempts(), j.attempts(),
        j.submittedAt(), j.submittedBy(), j.workerId(), j.carteId(), j.dispatchedAt(), j.startedAt(), j.endedAt(),
        j.placement(), j.error(), j.errorCode(), sp == null ? null : sp.runId(), sp == null ? null : sp.needsAllSteps(),
        sp == null ? null : sp.requestedBy(), sp == null ? null : sp.origin(), assignment);
  }

  Map<String, String> readMap(String text) {
    return text == null || text.isBlank() ? Map.of() : new TreeMap<>(json.readValue(text, MAP));
  }

  private static Map<String, String> checkNamedValues(String field, Map<String, String> values) {
    if (values == null) {
      return Map.of();
    }
    if (values.size() > MAX_NAMED_VALUES) {
      throw invalid(field + " has more than " + MAX_NAMED_VALUES + " entries");
    }
    for (var e : values.entrySet()) {
      if (e.getKey() == null || !NAME.matcher(e.getKey()).matches()) {
        throw invalid(field + " has an invalid name: '" + e.getKey() + "'");
      }
      if (e.getValue() == null) {
        throw invalid(field + "." + e.getKey() + " has no value");
      }
      if (e.getValue().length() > MAX_VALUE_LENGTH) {
        throw invalid(field + "." + e.getKey() + " is longer than " + MAX_VALUE_LENGTH + " characters");
      }
    }
    return new TreeMap<>(values);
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

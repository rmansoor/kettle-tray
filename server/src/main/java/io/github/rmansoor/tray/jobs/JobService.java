package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Expected;
import io.github.rmansoor.tray.api.Dtos.ExpectedWait;
import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.history.PipelineHistory;
import io.github.rmansoor.tray.api.Dtos.JobAttempt;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.api.Dtos.PlacementPreview;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
  private final io.github.rmansoor.tray.events.RunEventBuffer eventBuffer;
  private final PipelineHistory history;

  private final FairnessProperties fairness;

  public JobService(JobRepository repo, Clock clock, JsonMapper json, PlacementService placement,
      WorkerRepository workers, CarteClient carte, TransactionTemplate tx,
      io.github.rmansoor.tray.events.RunEventBuffer eventBuffer, PipelineHistory history,
      FairnessProperties fairness) {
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

  @Transactional
  public Job submit(JobSubmission s, String submittedBy) {
    Map<String, String> parameters = checkNamedValues("parameters", s.parameters());
    Map<String, String> variables = checkNamedValues("variables", s.variables());
    Map<String, String> labels = s.requiredLabels() == null ? Map.of() : new TreeMap<>(s.requiredLabels());
    if (labels.size() > MAX_NAMED_VALUES) {
      throw invalid("requiredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    Map<String, String> preferred = s.preferredLabels() == null ? Map.of() : new TreeMap<>(s.preferredLabels());
    if (preferred.size() > MAX_NAMED_VALUES) {
      throw invalid("preferredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    if ("repository".equals(s.source().type()) && (s.source().repository() == null || s.source().repository().isBlank())) {
      throw invalid("source.repository is required for a repository source");
    }
    String name = s.name() == null || s.name().isBlank() ? defaultName(s.source().path()) : s.name().trim();
    // CWDI-334: only a caller with the submit-on-behalf right may say whom a job is for; anyone else's job is theirs.
    boolean named = trimmed(s.owner()) != null || trimmed(s.project()) != null;
    boolean onBehalf = named && fairness.mayActFor(submittedBy);
    if (named && !onBehalf) {
      audit.info("{} named owner '{}' and project '{}' without the right to submit on behalf of others; ignored, "
          + "the job counts as {}'s", submittedBy, cutForLog(s.owner()), cutForLog(s.project()), submittedBy);
    }
    JobRow row = new JobRow(
        UUID.randomUUID().toString(), 0, JobState.QUEUED, s.kind(), name, s.source().type(), s.source().path(),
        blankToNull(s.source().repository()), json.writeValueAsString(parameters), json.writeValueAsString(variables),
        json.writeValueAsString(labels), s.priority() == null ? DEFAULT_PRIORITY : s.priority(), s.timeoutSeconds(),
        s.maxAttempts() == null ? 1 : s.maxAttempts(), 0, clock.instant(), submittedBy, null, null, null, null, null,
        null, null, null, null, null, preferred.isEmpty() ? null : json.writeValueAsString(preferred),
        onBehalf ? trimmed(s.owner()) : null, onBehalf ? trimmed(s.project()) : null);
    repo.insert(row);
    history.assign(row.jobId(), row.kind(), row.sourceType(), row.sourceRepository(), row.sourcePath(),
        blankToNull(s.source().id()));
    audit.info("job {} queued: {} {} '{}' by {}", row.jobId(), row.kind(), row.sourcePath(), row.name(), submittedBy);
    return toJob(repo.find(row.jobId()).orElseThrow());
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
    switch (j.state()) {
      case QUEUED -> {
        if (!repo.compareAndSetState(jobId, JobState.QUEUED, JobState.CANCELLED, now, why)) {
          return cancel(requestedId, actor); // dispatched meanwhile: cancel it there
        }
        audit.info("job {} cancelled by {}", jobId, actor);
        eventBuffer.finalise(jobId, "cancelled", why);
      }
      case DISPATCHED, RUNNING -> {
        Boolean ended = tx.execute(status -> {
          boolean ok = repo.endActive(jobId, j.state(), j.workerId(), JobState.CANCELLED, now, why);
          if (ok) {
            repo.recordAttempt(jobId, "CANCELLED", true, now, why);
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
        .map(a -> new JobAttempt(a.attempt(), a.counted(), a.workerId(), a.carteId(), a.dispatchedAt(),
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
    PlacementDecision d = placement.place(readMap(j.requiredLabelsJson()), readMap(j.preferredLabelsJson()), Set.of(),
        e == null ? null : e.heapBytes());
    return new PlacementPreview(jobId, d.workerId(), d.reason(), d.candidates());
  }

  @Transactional(readOnly = true)
  public int queueDepth() {
    return repo.countInState(JobState.QUEUED);
  }

  Job toJob(JobRow j) {
    return toJob(j, expected(List.of(j)), Map.of());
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
    WaitForecast.Wait w = j.state() == JobState.QUEUED ? waits.get(j.jobId()) : null;
    return new Job(
        j.jobId(), j.state(), j.kind(), j.name(),
        new JobSource(j.sourceType(), j.sourcePath(), j.sourceRepository(), j.sourceId()),
        List.copyOf(readMap(j.parametersJson()).keySet()), List.copyOf(readMap(j.variablesJson()).keySet()),
        readMap(j.requiredLabelsJson()), j.priority(), j.timeoutSeconds(), j.maxAttempts(), j.attempts(),
        j.submittedAt(), j.submittedBy(), j.workerId(), j.carteId(), j.dispatchedAt(), j.startedAt(), j.endedAt(),
        j.placement(), j.error(), j.errorCode(), j.pipelineKey() == null ? null : expected.get(j.pipelineKey()),
        w == null ? null : new ExpectedWait(w.lowMs(), w.highMs(), w.unknownAhead(), "estimate"),
        readMap(j.preferredLabelsJson()), j.ownerOrSubmitter(), j.project());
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

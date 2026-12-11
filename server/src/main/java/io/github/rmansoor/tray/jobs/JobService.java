package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.Job;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.api.Dtos.PlacementPreview;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.registry.ApiException;
import java.time.Clock;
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

  public JobService(JobRepository repo, Clock clock, JsonMapper json, PlacementService placement) {
    this.placement = placement;
    this.repo = repo;
    this.clock = clock;
    this.json = json;
  }

  @Transactional
  public Job submit(JobSubmission s, String submittedBy) {
    Map<String, String> parameters = checkNamedValues("parameters", s.parameters());
    Map<String, String> variables = checkNamedValues("variables", s.variables());
    Map<String, String> labels = s.requiredLabels() == null ? Map.of() : new TreeMap<>(s.requiredLabels());
    if (labels.size() > MAX_NAMED_VALUES) {
      throw invalid("requiredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    if ("repository".equals(s.source().type()) && (s.source().repository() == null || s.source().repository().isBlank())) {
      throw invalid("source.repository is required for a repository source");
    }
    String name = s.name() == null || s.name().isBlank() ? defaultName(s.source().path()) : s.name().trim();
    JobRow row = new JobRow(
        UUID.randomUUID().toString(), 0, JobState.QUEUED, s.kind(), name, s.source().type(), s.source().path(),
        blankToNull(s.source().repository()), json.writeValueAsString(parameters), json.writeValueAsString(variables),
        json.writeValueAsString(labels), s.priority() == null ? DEFAULT_PRIORITY : s.priority(), s.timeoutSeconds(),
        s.maxAttempts() == null ? 1 : s.maxAttempts(), 0, clock.instant(), submittedBy, null, null, null, null, null,
        null, null);
    repo.insert(row);
    audit.info("job {} queued: {} {} '{}' by {}", row.jobId(), row.kind(), row.sourcePath(), row.name(), submittedBy);
    return toJob(repo.find(row.jobId()).orElseThrow());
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

  /** Only a queued job can be cancelled for now; stopping a running one comes with CWDI-190. */
  @Transactional
  public Job cancel(String requestedId, String actor) {
    String jobId = checkId(requestedId);
    JobRow j = repo.findForUpdate(jobId).orElseThrow(() -> unknownJob(jobId));
    if (j.state() != JobState.QUEUED) {
      throw ApiException.invalidState("Job " + jobId + " is " + j.state() + "; only QUEUED jobs can be cancelled.");
    }
    repo.compareAndSetState(jobId, JobState.QUEUED, JobState.CANCELLED, clock.instant(), "cancelled by " + actor);
    audit.info("job {} cancelled by {}", jobId, actor);
    return toJob(repo.find(jobId).orElseThrow());
  }

  /** Where a queued job would run now, without dispatching it. */
  @Transactional(readOnly = true)
  public PlacementPreview previewPlacement(String requestedId) {
    String jobId = checkId(requestedId);
    JobRow j = repo.find(jobId).orElseThrow(() -> unknownJob(jobId));
    if (j.state() != JobState.QUEUED) {
      throw ApiException.invalidState("Job " + jobId + " is " + j.state() + "; only a QUEUED job has a placement to preview.");
    }
    PlacementDecision d = placement.place(readMap(j.requiredLabelsJson()), Set.of());
    return new PlacementPreview(jobId, d.workerId(), d.reason(), d.candidates());
  }

  @Transactional(readOnly = true)
  public int queueDepth() {
    return repo.countInState(JobState.QUEUED);
  }

  Job toJob(JobRow j) {
    return new Job(
        j.jobId(), j.state(), j.kind(), j.name(), new JobSource(j.sourceType(), j.sourcePath(), j.sourceRepository()),
        List.copyOf(readMap(j.parametersJson()).keySet()), List.copyOf(readMap(j.variablesJson()).keySet()),
        readMap(j.requiredLabelsJson()), j.priority(), j.timeoutSeconds(), j.maxAttempts(), j.attempts(),
        j.submittedAt(), j.submittedBy(), j.workerId(), j.carteId(), j.dispatchedAt(), j.startedAt(), j.endedAt(),
        j.placement(), j.error());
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

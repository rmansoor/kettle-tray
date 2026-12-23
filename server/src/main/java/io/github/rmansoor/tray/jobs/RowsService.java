package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RowsRequest;
import io.github.rmansoor.tray.jobs.WorkerRunCall.Question;
import io.github.rmansoor.tray.jobs.WorkerRunCall.Ready;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a transformation's rows on a worker (CWDI-332), so reports and dashboards can read a transformation that runs
 * there. Nothing is queued or kept: Tray picks a worker the way it places a job, asks it with a signed call, and
 * relays the rows as they come.
 *
 * <p>Who may ask, and what they may ask for, are the rules for submitting a job: the same tokens (SecurityConfig),
 * and the same checks on the source, parameters, variables and labels ({@link SubmissionRules}). So reading rows never
 * reaches further than running the transformation would. The limits are Tray's settings ({@link RowsProperties}) or
 * lower. The audit log says who read what, never the values.
 *
 * <p>The answer is JSON lines: the fields, one array per row, and an end line that Tray writes itself, with the rows
 * Tray sent, whether a limit stopped them, and whether the transformation failed.
 */
@Service
public class RowsService {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  static final Question ROWS = new Question("rows", "rows", RegistryService.ROWS, "/kettle/trayRows/", "CWDI-332",
      64 * 1024);
  /** The fields line can be long for a wide step, but not this long. */
  static final int MAX_FIELDS_LINE = 1024 * 1024;
  /** Tray cuts the call off this long after the worker's own time limit. */
  static final Duration GRACE = Duration.ofSeconds(15);

  /** Opens the caller's answer: 200, its type and headers. Called once the worker's first line is good. */
  public interface Sink {
    OutputStream open() throws IOException;
  }

  /** The caller went away while rows were being sent. */
  static final class CallerGone extends RuntimeException {
    private static final long serialVersionUID = 1L;

    CallerGone() {
      super(null, null, false, false);
    }
  }

  record Limits(long maxRows, long maxBytes, int maxSeconds) {}

  record Result(long rows, boolean truncated, String stoppedBy, String error) {}

  private final RowsProperties props;
  private final PlacementService placement;
  private final WorkerRepository workers;
  private final WorkerRunCall worker;
  private final JsonMapper json;
  private final Semaphore reads;
  private final SourceRules sources;
  private final JobRepository jobs;

  RowsService(RowsProperties props, PlacementService placement, WorkerRepository workers, WorkerRunCall worker,
      JsonMapper json, SourceRules sources, JobRepository jobs) {
    this.jobs = jobs;
    this.sources = sources == null ? SourceRules.off() : sources;
    this.props = props == null ? RowsProperties.defaults() : props;
    this.placement = placement;
    this.workers = workers;
    this.worker = worker;
    this.json = json;
    this.reads = new Semaphore(this.props.maxConcurrent());
  }

  /** @throws ApiException before any row is sent: 400, 404, 409 or 503 */
  public void read(RowsRequest r, String caller, Sink sink) {
    if (ServerRuns.SOURCE.equals(r.source().type())) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
          "Rows are read here from file and repository sources only. A preview of the Pentaho Server is a job: "
              + "submit it with preview set, then read its rows at /api/v1/jobs/{jobId}/rows.");
    }
    SubmissionRules.Checked checked = SubmissionRules.check(r.source(), r.parameters(), r.variables(),
        r.requiredLabels(), r.preferredLabels(), sources, caller);
    Limits limits = new Limits(
        limit("maxRows", r.maxRows(), props.maxRows(), "tray.rows.max-rows"),
        limit("maxBytes", r.maxBytes(), props.maxBytes(), "tray.rows.max-bytes"),
        (int) limit("maxSeconds", r.maxSeconds() == null ? null : r.maxSeconds().longValue(), props.maxSeconds(),
            "tray.rows.max-seconds"));
    if (!reads.tryAcquire()) {
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "too_many_reads", "Tray is relaying "
          + props.maxConcurrent() + " reads of rows already (tray.rows.max-concurrent); try again shortly.");
    }
    String readId = UUID.randomUUID().toString();
    String what = "step '" + cut(r.step()) + "' of " + r.source().type() + " " + cut(r.source().path());
    try {
      String workerId = pick(checked);
      Ready ready = worker.ready(ROWS, workerId);
      Map<String, Object> ask = new LinkedHashMap<>();
      ask.put("trayJobId", readId);
      ask.put("kind", "trans");
      Map<String, Object> source = new LinkedHashMap<>();
      source.put("type", r.source().type());
      source.put("path", r.source().path());
      if (r.source().repository() != null && !r.source().repository().isBlank()) {
        source.put("repository", r.source().repository());
      }
      ask.put("source", source);
      ask.put("parameters", checked.parameters());
      ask.put("variables", checked.variables());
      ask.put("step", r.step().trim());
      ask.put("maxRows", limits.maxRows());
      ask.put("maxBytes", limits.maxBytes());
      ask.put("maxSeconds", limits.maxSeconds());
      audit.info("rows {}: {} reads {} on worker {}", readId, caller, what, workerId);
      Result result;
      try {
        result = worker.stream(ROWS, ready, ask, Duration.ofSeconds(limits.maxSeconds()).plus(GRACE),
            RowsService::refusal, in -> relay(in, sink, limits));
      } catch (CallerGone e) {
        audit.info("rows {}: the caller went away; the worker stops the transformation", readId);
        return;
      }
      audit.info("rows {}: {} rows sent{}{}", readId, result.rows(),
          result.stoppedBy() == null ? "" : ", stopped by " + result.stoppedBy(),
          result.error() == null ? "" : ", " + result.error());
    } catch (ApiException e) {
      audit.info("rows {}: {} could not read {}: {}", readId, caller, what, e.code());
      throw e;
    } finally {
      reads.release();
    }
  }

  /**
   * Relays the rows a preview job's run kept on its worker (CWDI-329). The worker collects them from the run itself,
   * up to the preview's row count, and answers once the preview step is done or the run ended; Tray asks the worker
   * the job went to, with the same signed call as for other rows. Only previews of the Pentaho Server have rows here;
   * for any other job, or someone else's, the answer is that there is no such job.
   *
   * @param admin the caller has Tray's admin token; anyone else must be the run's submitter
   * @throws ApiException before any row is sent: 404, 409 or 503
   */
  public void readPreview(String jobId, String caller, boolean admin, Sink sink) {
    JobRepository.JobRow j = jobs.find(jobId).orElse(null);
    if (j == null || !j.preview() || j.server() == null || !admin && !j.submittedBy().equals(caller)) {
      throw new ApiException(HttpStatus.NOT_FOUND, "unknown_job", "No such preview.");
    }
    if (j.workerId() == null || j.carteId() == null) {
      throw j.state() == JobState.QUEUED || j.state() == JobState.DISPATCHED
          ? new ApiException(HttpStatus.CONFLICT, "not_started", "The preview hasn't started yet; ask again shortly.")
          : new ApiException(HttpStatus.GONE, "no_rows", "The preview ended without a run, so it has no rows.");
    }
    if (!reads.tryAcquire()) {
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "too_many_reads", "Tray is relaying "
          + props.maxConcurrent() + " reads of rows already (tray.rows.max-concurrent); try again shortly.");
    }
    Limits limits = new Limits(props.maxRows(), props.maxBytes(), props.maxSeconds());
    try {
      Ready ready = worker.ready(ROWS, j.workerId());
      Map<String, Object> ask = new LinkedHashMap<>();
      ask.put("trayJobId", j.jobId());
      ask.put("kept", true);
      ask.put("maxBytes", limits.maxBytes());
      ask.put("maxSeconds", limits.maxSeconds());
      audit.info("preview rows of job {}: read by {} from worker {}", j.jobId(), caller, j.workerId());
      Result result;
      try {
        result = worker.stream(ROWS, ready, ask, Duration.ofSeconds(limits.maxSeconds()).plus(GRACE),
            RowsService::previewRefusal, in -> relay(in, sink, limits));
      } catch (CallerGone e) {
        audit.info("preview rows of job {}: the caller went away", j.jobId());
        return;
      }
      audit.info("preview rows of job {}: {} rows sent{}{}", j.jobId(), result.rows(),
          result.stoppedBy() == null ? "" : ", stopped by " + result.stoppedBy(),
          result.error() == null ? "" : ", " + result.error());
    } catch (ApiException e) {
      audit.info("preview rows of job {}: {} could not read them: {}", j.jobId(), caller, e.code());
      throw e;
    } finally {
      reads.release();
    }
  }

  /** The worker's refusals for kept preview rows; nothing the worker wrote is passed on. */
  private static ApiException previewRefusal(int status, String error) {
    if (status == 404 && error.equals("not_found")) {
      return new ApiException(HttpStatus.GONE, "no_rows",
          "The worker no longer has this preview's rows: they were read already, or the run ended and they were freed.");
    }
    if (status == 503 && error.equals("shutting_down")) {
      return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker", "The preview's worker is shutting down.");
    }
    return null;
  }

  /** The caller's limit, or Tray's when left out; asking for more than Tray allows is an error, not quietly less. */
  private static long limit(String field, Long asked, long allowed, String setting) {
    if (asked == null) {
      return allowed;
    }
    if (asked > allowed) {
      throw SubmissionRules.invalid(field + " can be at most " + allowed + " here (" + setting + ")");
    }
    return asked;
  }

  /** A worker that can read rows, by the rules that place a job; only workers that offer rows are considered. */
  private String pick(SubmissionRules.Checked checked) {
    Set<String> without = workers.findAll().stream().filter(w -> !w.can(RegistryService.ROWS))
        .map(WorkerRepository.WorkerRow::workerId).collect(Collectors.toSet());
    PlacementDecision d = placement.place(checked.requiredLabels(), checked.preferredLabels(), without, null);
    if (!d.placed()) {
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker", "No worker can read these rows now: "
          + d.reason() + ". Only workers whose Tray plugin offers rows (CWDI-332) over https, or with "
          + "log_allow_http on, are considered.");
    }
    return d.workerId();
  }

  /** The worker's refusals that mean something for rows; nothing the worker wrote is passed on. */
  private static ApiException refusal(int status, String error) {
    if (status == 404 && error.equals("not_found")) {
      return new ApiException(HttpStatus.NOT_FOUND, "not_found",
          "The worker has no such transformation, or the transformation has no such step.");
    }
    if (status == 400 && error.equals("invalid_request")) {
      return SubmissionRules.invalid("the worker refused the request; check the source and the step");
    }
    if (status == 500 && error.equals("start_failed")) {
      return new ApiException(HttpStatus.CONFLICT, "rows_start_failed",
          "The worker couldn't start the transformation; its log says why.");
    }
    if (status == 503 && error.equals("shutting_down")) {
      return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker",
          "The worker Tray picked is shutting down; try again.");
    }
    return null;
  }

  private Result relay(InputStream raw, Sink sink, Limits limits) {
    BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
    JsonNode fields;
    try {
      byte[] first = line(in, MAX_FIELDS_LINE);
      JsonNode n = first == null ? null : parse(first);
      fields = n == null ? null : n.get("fields");
    } catch (IOException e) {
      throw ROWS.unavailable("the worker's answer broke off");
    }
    if (fields == null || !fields.isArray()) {
      throw ROWS.unavailable("the answer didn't start with the fields");
    }
    OutputStream out;
    try {
      out = sink.open();
    } catch (IOException e) {
      throw new CallerGone();
    }
    write(out, json.writeValueAsBytes(Map.of("fields", fields)));
    long rows = 0;
    long bytes = 0;
    String stoppedBy = null;
    String error = null;
    boolean truncated = false;
    while (true) {
      byte[] line;
      try {
        // A row longer than all the bytes allowed can't be sent anyway.
        line = line(in, (int) Math.min(Integer.MAX_VALUE - 8, limits.maxBytes()));
      } catch (LineTooLong e) {
        stoppedBy = "maxBytes";
        truncated = true;
        break;
      } catch (IOException e) {
        error = "the worker's answer broke off";
        truncated = true;
        break;
      }
      if (line == null) {
        error = "the worker stopped sending before the end";
        truncated = true;
        break;
      }
      if (line.length == 0) {
        continue;
      }
      if (line[0] == '[') {
        if (rows >= limits.maxRows()) {
          stoppedBy = "maxRows";
          truncated = true;
          break;
        }
        if (bytes + line.length + 1 > limits.maxBytes()) {
          stoppedBy = "maxBytes";
          truncated = true;
          break;
        }
        write(out, line);
        rows++;
        bytes += line.length + 1;
        if (available(in) == 0) {
          flush(out); // nothing more waiting: let the caller have what came
        }
        continue;
      }
      JsonNode end = parse(line);
      if (end == null || !end.path("end").asBoolean(false)) {
        error = "the worker sent something that isn't a row";
        truncated = true;
        break;
      }
      truncated = end.path("truncated").asBoolean(false);
      String by = end.path("stoppedBy").asString("");
      stoppedBy = Set.of("maxRows", "maxBytes", "maxSeconds").contains(by) ? by : truncated ? "worker" : null;
      if (end.hasNonNull("error")) {
        error = "the transformation failed on the worker; its log there says why";
      }
      break;
    }
    Map<String, Object> end = new LinkedHashMap<>();
    end.put("end", true);
    end.put("rows", rows);
    end.put("truncated", truncated);
    end.put("stoppedBy", stoppedBy);
    end.put("error", error);
    write(out, json.writeValueAsBytes(end));
    flush(out);
    return new Result(rows, truncated, stoppedBy, error);
  }

  private static final class LineTooLong extends IOException {
    private static final long serialVersionUID = 1L;
  }

  /** The next line without its newline, or null at the end. */
  private static byte[] line(InputStream in, int max) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int c;
    while ((c = in.read()) != -1) {
      if (c == '\n') {
        return b.toByteArray();
      }
      if (b.size() >= max) {
        throw new LineTooLong();
      }
      b.write(c);
    }
    return b.size() == 0 ? null : b.toByteArray();
  }

  private static int available(InputStream in) {
    try {
      return in.available();
    } catch (IOException e) {
      return 0;
    }
  }

  private static void write(OutputStream out, byte[] line) {
    try {
      out.write(line);
      out.write('\n');
    } catch (IOException e) {
      throw new CallerGone();
    }
  }

  private static void flush(OutputStream out) {
    try {
      out.flush();
    } catch (IOException e) {
      throw new CallerGone();
    }
  }

  private JsonNode parse(byte[] line) {
    try {
      JsonNode n = json.readTree(line);
      return n != null && n.isObject() ? n : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static String cut(String s) {
    if (s == null) {
      return "";
    }
    String t = s.replaceAll("[\\r\\n\\t]", " ").trim();
    return t.length() <= 200 ? t : t.substring(0, 199) + "…";
  }
}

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
import java.util.List;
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
  private final FairnessProperties fairness;
  private final ActiveScans scans;
  /** Picking a worker for a scan and counting it there happen together, so two scans can't take one free slot. */
  private final Object scanPlacement = new Object();

  RowsService(RowsProperties props, PlacementService placement, WorkerRepository workers, WorkerRunCall worker,
      JsonMapper json, SourceRules sources, JobRepository jobs, FairnessProperties fairness, ActiveScans scans) {
    this.fairness = fairness == null ? FairnessProperties.defaults() : fairness;
    this.scans = scans == null ? new ActiveScans() : scans;
    this.jobs = jobs;
    this.sources = sources == null ? SourceRules.builtIn() : sources;
    this.props = props == null ? RowsProperties.defaults() : props;
    this.placement = placement;
    this.workers = workers;
    this.worker = worker;
    this.json = json;
    this.reads = new Semaphore(this.props.maxConcurrent());
  }

  /** For scan runs of the Pentaho Server (CWDI-513); absent in tests that build this by hand. */
  private ServerRuns serverRuns;
  private io.github.rmansoor.tray.registry.ServerRunApprovals approvals;
  private io.github.rmansoor.tray.config.ServerRunProperties servers;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void serverRuns(ServerRuns serverRuns, io.github.rmansoor.tray.registry.ServerRunApprovals approvals,
      io.github.rmansoor.tray.config.ServerRunProperties servers) {
    this.serverRuns = serverRuns;
    this.approvals = approvals;
    this.servers = servers;
  }

  /** A data service scan's own limits (CWDI-513); the defaults in tests that build this by hand. */
  private ScanProperties scanLimits = ScanProperties.defaults();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void scanLimits(ScanProperties scanLimits) {
    this.scanLimits = scanLimits == null ? ScanProperties.defaults() : scanLimits;
  }

  /** @throws ApiException before any row is sent: 400, 404, 409 or 503 */
  public void read(RowsRequest r, String caller, Sink sink) {
    if (r.scan() != null || r.arrow()) {
      readScan(r, caller, sink);
      return;
    }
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
    ActiveScans.Handle reading = null;
    try {
      String workerId;
      synchronized (scanPlacement) {
        // Picked and counted together, as for scans: the read takes a slot on its worker until its rows end, so
        // placement keeps to the worker's slots between heartbeats.
        workerId = pick(checked);
        reading = scans.reading(workerId);
      }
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
      if (reading != null) {
        reading.close();
      }
      reads.release();
    }
  }

  /** The most bytes of push-down a scan may carry: a planner's filters, never data. */
  static final int MAX_PUSH_DOWN = 64 * 1024;
  /** The worker's end line after the Arrow stream. */
  static final int MAX_END_LINE = 64 * 1024;

  /**
   * A data service scan (CWDI-492, design 6.5): the rows of a published service's step for one SQL query, as an Arrow
   * IPC stream. Who may ask and what they may ask for are the rules for rows. What differs:
   * <ul>
   *   <li>the scan takes a worker slot, counted with jobs, and waits up to {@code tray.rows.scan-wait-seconds} for
   *       one; while it waits, no batch job is started (interactive priority);</li>
   *   <li>it counts for its owner and project in fair sharing; a caller may name them only with the right to submit
   *       on behalf of others ({@code tray.fairness.submit-on-behalf}), else the scan is the caller's;</li>
   *   <li>reaching a limit is an error, not a short result: a query must never get part of a service's rows as if it
   *       were all of them. A run of the server may ask for {@code scan.cutAtRowLimit} (CWDI-517): at the row limit
   *       the end line keeps the error and also says {@code "cut": true}, so only a caller that asked uses the
   *       rows;</li>
   *   <li>after the stream's end marker comes one JSON end line (ScanEnd); when the worker breaks off, Tray ends the
   *       stream itself and the end line has the error.</li>
   * </ul>
   */
  private void readScan(RowsRequest r, String caller, Sink sink) {
    if (r.scan() == null || !r.arrow()) {
      throw SubmissionRules.invalid("a scan is answered as Arrow: send scan with format arrow");
    }
    boolean server = ServerRuns.SOURCE.equals(r.source().type());
    String runId = server ? checkServerScan(r, caller) : null;
    if (!server && (r.runId() != null || r.requestedBy() != null || r.source().kettle() != null)) {
      throw SubmissionRules.invalid("runId, requestedBy and source.kettle are only for a server source");
    }
    if (!server && Boolean.TRUE.equals(r.scan().cutAtRowLimit())) {
      throw SubmissionRules.invalid("scan.cutAtRowLimit is only for a scan that is a run of the server");
    }
    boolean cutAtRowLimit = server && Boolean.TRUE.equals(r.scan().cutAtRowLimit());
    io.github.rmansoor.tray.api.Dtos.ScanSpec scan = r.scan();
    String pushDown = scan.pushDown() == null || scan.pushDown().isNull() ? null
        : json.writeValueAsString(scan.pushDown());
    if (pushDown != null && (!scan.pushDown().isObject() || pushDown.length() > MAX_PUSH_DOWN)) {
      throw SubmissionRules.invalid("scan.pushDown must be an object of at most " + MAX_PUSH_DOWN + " bytes");
    }
    java.util.Set<String> names = new java.util.HashSet<>();
    for (var c : scan.columns()) {
      if (!names.add(c.name())) {
        throw SubmissionRules.invalid("scan.columns names " + cut(c.name()) + " twice");
      }
    }
    SubmissionRules.Checked checked = SubmissionRules.check(r.source(), r.parameters(), r.variables(),
        r.requiredLabels(), r.preferredLabels(), sources, caller);
    Limits limits = new Limits(
        limit("maxRows", r.maxRows(), scanLimits.maxRows(), "tray.scans.max-rows"),
        limit("maxBytes", r.maxBytes(), scanLimits.maxBytes(), "tray.scans.max-bytes"),
        (int) limit("maxSeconds", r.maxSeconds() == null ? null : r.maxSeconds().longValue(), scanLimits.maxSeconds(),
            "tray.scans.max-seconds"));
    String readId = UUID.randomUUID().toString();
    boolean named = blank(scan.owner()) != null || blank(scan.project()) != null;
    boolean onBehalf = named && fairness.mayActFor(caller);
    if (named && !onBehalf) {
      audit.info("scan {}: {} named owner '{}' and project '{}' without the right to act for others; ignored, the "
          + "scan counts as {}'s", readId, caller, cut(scan.owner()), cut(scan.project()), caller);
    }
    String owner = onBehalf && blank(scan.owner()) != null ? blank(scan.owner()) : caller;
    String project = onBehalf ? blank(scan.project()) : null;
    if (!reads.tryAcquire()) {
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "too_many_reads", "Tray is relaying "
          + props.maxConcurrent() + " reads of rows already (tray.rows.max-concurrent); try again shortly.");
    }
    String what = "service " + cut(scan.service()) + " (step '" + cut(r.step()) + "' of " + r.source().type() + " "
        + cut(r.source().path()) + ")";
    ActiveScans.Handle running = null;
    try {
      String workerId;
      synchronized (scanPlacement) {
        if (server && scans.serverScan(caller, runId).isPresent()) {
          throw new ApiException(HttpStatus.CONFLICT, "run_id_used", "A run with this runId exists already.");
        }
        workerId = pickForScan(checked, server ? r.source().kettle() : null);
        ActiveScans.ServerScan serverScan = server ? serverScan(r, caller, runId, readId, workerId, owner, project)
            : null;
        running = scans.started(workerId, owner, project, serverScan);
      }
      Ready ready = worker.ready(ROWS, workerId);
      Map<String, Object> ask = new LinkedHashMap<>();
      ask.put("trayJobId", readId);
      ask.put("kind", "trans");
      Map<String, Object> source = new LinkedHashMap<>();
      source.put("type", r.source().type());
      if (server) {
        // The worker claims the pipeline from the server, as for any run of the Pentaho Server; it has no path here.
        ask.put("source", source);
        ask.put("runId", runId);
        ask.put("attempt", 1);
        ask.put("serverUrl", servers.servers().get(caller));
      } else {
        source.put("path", r.source().path());
        if (r.source().repository() != null && !r.source().repository().isBlank()) {
          source.put("repository", r.source().repository());
        }
        ask.put("source", source);
        ask.put("parameters", checked.parameters());
        ask.put("variables", checked.variables());
      }
      ask.put("step", r.step().trim());
      ask.put("maxRows", limits.maxRows());
      ask.put("maxBytes", limits.maxBytes());
      ask.put("maxSeconds", limits.maxSeconds());
      ask.put("format", "arrow");
      Map<String, Object> s = new LinkedHashMap<>();
      s.put("service", scan.service());
      s.put("version", scan.version());
      s.put("columns", scan.columns());
      s.put("pushDown", scan.pushDown() == null || scan.pushDown().isNull() ? null : scan.pushDown());
      s.put("limit", scan.limit());
      ask.put("scan", s);
      audit.info("scan {}: {} scans {} on worker {} for owner {}{}{}", readId, caller, what, workerId, owner,
          project == null ? "" : " in project " + cut(project),
          server ? " (run " + runId + " for " + cut(r.requestedBy()) + ")" : "");
      ScanResult result;
      try {
        result = worker.stream(ROWS, ready, ask, Duration.ofSeconds(limits.maxSeconds()).plus(GRACE),
            RowsService::refusal, in -> relayArrow(in, sink, limits, cutAtRowLimit));
      } catch (CallerGone e) {
        audit.info("scan {}: the caller went away; the worker stops the pipeline", readId);
        return;
      }
      audit.info("scan {}: {} rows in {} bytes sent{}{}", readId, result.rows(), result.bytes(),
          result.pushDown() == null ? "" : ", push-down " + result.pushDown(),
          result.error() == null ? "" : ", failed: " + result.error());
    } catch (ApiException e) {
      audit.info("scan {}: {} could not scan {}: {}", readId, caller, what, e.code());
      throw e;
    } finally {
      if (running != null) {
        running.close();
      }
      reads.release();
    }
  }

  /**
   * Checks a scan run of the Pentaho Server (CWDI-513) before anything else happens: only a server with its address in
   * {@code tray.server-runs.servers} sends one, with its own run id, its Kettle line and the person it reads for, and no
   * values: the worker gets the pipeline and everything else from the server, sealed for it.
   *
   * @return the run id, in lower case
   */
  private String checkServerScan(RowsRequest r, String caller) {
    if (serverRuns == null || servers == null || !servers.servers().containsKey(caller)) {
      throw new ApiException(HttpStatus.FORBIDDEN, "server_runs_not_allowed",
          "Only a Pentaho Server named in tray.server-runs.servers sends scans of its own pipelines.");
    }
    if (r.runId() == null || r.source().kettle() == null || r.requestedBy() == null || r.requestedBy().isBlank()) {
      throw SubmissionRules.invalid("runId, source.kettle and requestedBy are required for a server source");
    }
    if (r.source().repository() != null) {
      throw SubmissionRules.invalid("a server source has no source.repository");
    }
    if ((r.parameters() != null && !r.parameters().isEmpty()) || (r.variables() != null && !r.variables().isEmpty())) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "values_not_allowed", "A server source has no parameters or "
          + "variables in Tray; the worker gets them from the server.");
    }
    String runId = r.runId().toLowerCase(java.util.Locale.ROOT);
    if (jobs != null && jobs.findByRunId(caller, runId).isPresent()) {
      throw new ApiException(HttpStatus.CONFLICT, "run_id_used", "A run with this runId exists already.");
    }
    return runId;
  }

  /**
   * What {@code GET /jobs/by-run/{runId}} answers the server while the scan's rows flow: the worker, attempt 1 and the
   * keys the administrator approved for it, so the server seals the run's package for that worker only.
   */
  private ActiveScans.ServerScan serverScan(RowsRequest r, String caller, String runId, String readId, String workerId,
      String owner, String project) {
    WorkerRepository.WorkerRow w = workers.find(workerId).orElseThrow(() -> new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE, "no_worker", "The worker Tray picked has gone; try again."));
    io.github.rmansoor.tray.registry.RunKeys.Pair keys = approvals.approvedKeys(w, approvals.describe(w).fingerprint());
    if (keys == null) {
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker",
          "The worker Tray picked has no approved keys for runs of the Pentaho Server now; try again.");
    }
    java.time.Instant now = java.time.Instant.now();
    io.github.rmansoor.tray.api.Dtos.Job job = new io.github.rmansoor.tray.api.Dtos.Job(readId, JobState.RUNNING,
        "trans", "scan " + cut(r.scan().service()), r.source(), List.of(), List.of(), Map.of(), 0, null, 1, 1, now,
        caller, workerId, null, now, now, null, null, null, null, null, null, Map.of(), owner, project, null, runId,
        null, r.requestedBy(), "scan",
        new io.github.rmansoor.tray.api.Dtos.Assignment(workerId, 1, keys.enc(), keys.sig()), null, null, null, null);
    return new ActiveScans.ServerScan(caller, runId, job);
  }

  /**
   * A worker with a free slot that offers rows; waits for one up to tray.rows.scan-wait-seconds.
   *
   * @param kettle for a scan run of the Pentaho Server, the Kettle line it needs: only workers approved for such runs
   *     take it. Null for every other scan, which workers that take only runs of the Pentaho Server would refuse.
   */
  private String pickForScan(SubmissionRules.Checked checked, String kettle) {
    long until = System.nanoTime() + Duration.ofSeconds(props.scanWaitSeconds()).toNanos();
    try (ActiveScans.Handle waiting = scans.waiting()) {
      while (true) {
        try {
          return pick(checked, kettle);
        } catch (ApiException e) {
          if (System.nanoTime() >= until) {
            throw e;
          }
        }
        try {
          scanPlacement.wait(200); // let go of the lock: other scans end and start meanwhile
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker", "Tray is shutting down.");
        }
      }
    }
  }

  record ScanResult(long rows, long bytes, String error, String pushDown) {}

  /** Relays the worker's Arrow stream whole message by whole message, then writes Tray's end line. */
  private ScanResult relayArrow(InputStream raw, Sink sink, Limits limits, boolean cutAtRowLimit) {
    BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
    ArrowRelay arrow = new ArrowRelay(in);
    ArrowRelay.Piece schema;
    try {
      schema = arrow.next(ArrowRelay.MAX_METADATA + 8L);
    } catch (IOException e) {
      throw ROWS.unavailable("the worker's answer didn't start with an Arrow schema");
    }
    if (schema == null || !schema.isSchema()) {
      throw ROWS.unavailable("the worker's answer didn't start with an Arrow schema");
    }
    OutputStream out;
    try {
      out = sink.open();
    } catch (IOException e) {
      throw new CallerGone();
    }
    writeRaw(out, schema.bytes());
    long rows = 0;
    long bytes = 0;
    String stoppedBy = null;
    String error = null;
    String pushDown = null;
    while (true) {
      ArrowRelay.Piece p;
      try {
        p = arrow.next(limits.maxBytes() - bytes);
      } catch (ArrowRelay.TooBig e) {
        stoppedBy = "maxBytes";
        break;
      } catch (ArrowRelay.NotArrow e) {
        error = "the worker sent something that isn't Arrow";
        break;
      } catch (IOException e) {
        error = "the worker's answer broke off";
        break;
      }
      if (p == null) { // the worker's end of stream: its end line follows
        JsonNode end;
        try {
          byte[] line = line(in, MAX_END_LINE);
          end = line == null ? null : parse(line);
        } catch (IOException e) {
          end = null;
        }
        if (end == null || !end.path("end").asBoolean(false)) {
          error = "the worker ended the stream without its end line";
          break;
        }
        String by = end.path("stoppedBy").asString("");
        if (Set.of("maxRows", "maxBytes", "maxSeconds").contains(by)) {
          stoppedBy = by;
        } else if (end.path("truncated").asBoolean(false)) {
          error = "the worker cut the rows short";
        } else if (end.hasNonNull("error")) {
          error = "the pipeline failed on the worker; its log there says why";
        } else if (end.path("rows").asLong(-1) != rows) {
          error = "the worker's row count doesn't match the rows it sent";
        }
        pushDown = pushDownSummary(end.path("pushDown"));
        break;
      }
      if (p.isSchema()) {
        error = "the worker sent a second schema";
        break;
      }
      if (rows + p.rows() > limits.maxRows()) {
        stoppedBy = "maxRows";
        break;
      }
      writeRaw(out, p.bytes());
      rows += p.rows();
      bytes += p.bytes().length;
      if (available(in) == 0) {
        flush(out);
      }
    }
    if (stoppedBy != null) {
      error = "the scan reached " + stoppedBy + " (" + switch (stoppedBy) {
        case "maxRows" -> limits.maxRows() + " rows";
        case "maxBytes" -> limits.maxBytes() + " bytes";
        default -> limits.maxSeconds() + " s";
      } + "); a data service scan never returns part of the rows as if it were all of them";
    }
    writeRaw(out, ArrowRelay.END_OF_STREAM);
    Map<String, Object> end = new LinkedHashMap<>();
    end.put("end", true);
    end.put("rows", rows);
    end.put("bytes", bytes);
    end.put("stoppedBy", stoppedBy);
    end.put("error", error);
    if (cutAtRowLimit && "maxRows".equals(stoppedBy)) {
      end.put("cut", true); // the rows sent are the first maxRows ones, whole batches; the error stays for older callers
    }
    end.put("pushDown", pushDown);
    write(out, json.writeValueAsBytes(end));
    flush(out);
    return new ScanResult(rows, bytes, error, pushDown);
  }

  /** What the worker did with the push-down, in Tray's words: applied, or why not. Nothing else the worker wrote. */
  private static String pushDownSummary(JsonNode p) {
    if (p == null || !p.isObject()) {
      return null;
    }
    String state = p.path("state").asString("");
    return Set.of("applied", "none", "version_mismatch", "not_pushable", "failed").contains(state) ? state : null;
  }

  private static void writeRaw(OutputStream out, byte[] b) {
    try {
      out.write(b);
    } catch (IOException e) {
      throw new CallerGone();
    }
  }

  private static String blank(String s) {
    return s == null || s.isBlank() ? null : s.trim();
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
    return pick(checked, null);
  }

  /** @param kettle see {@link #pickForScan} */
  private String pick(SubmissionRules.Checked checked, String kettle) {
    Set<String> without = new java.util.HashSet<>();
    Map<String, String> cannot = new java.util.HashMap<>();
    for (WorkerRepository.WorkerRow w : workers.findAll()) {
      if (!w.can(RegistryService.ROWS)) {
        without.add(w.workerId());
      } else if (kettle != null) {
        String why = serverRuns.problem(w, kettle);
        if (why != null) {
          cannot.put(w.workerId(), why);
        }
      } else if (w.can(io.github.rmansoor.tray.registry.ServerRunApprovals.SERVER_RUNS_ONLY)) {
        cannot.put(w.workerId(), ServerRuns.OTHER_JOBS);
      }
    }
    PlacementDecision d = placement.place(checked.requiredLabels(), checked.preferredLabels(), without, null, cannot);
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
    if (status == 503 && error.equals("busy")) {
      return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker",
          "The worker Tray picked reads rows in all of its slots now; try again shortly.", BUSY_RETRY_SECONDS);
    }
    if (status == 503 && error.equals("memory_high")) {
      return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no_worker",
          "The worker Tray picked takes no new work while its memory is high; try again shortly.",
          BUSY_RETRY_SECONDS);
    }
    return null;
  }

  /** When to try again after a worker answered busy or memory_high; the worker's own Retry-After isn't passed on. */
  static final int BUSY_RETRY_SECONDS = 5;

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

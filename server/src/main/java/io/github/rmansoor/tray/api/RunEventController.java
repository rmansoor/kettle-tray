package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.EventBatch;
import io.github.rmansoor.tray.events.PushSignatures;
import io.github.rmansoor.tray.events.RunEvent;
import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.runs.StreamedLogs;
import io.github.rmansoor.tray.events.RunEventBuffer.Slice;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.jobs.JobRepository.JobRow;
import io.github.rmansoor.tray.jobs.JobState;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live run events (CWDI-209).
 *
 * <ul>
 *   <li>{@code POST /api/v1/runs/{runId}/events}: the worker running a job pushes a batch. It needs the registration
 *       token (SecurityConfig) and the worker's signature over the request ({@link PushSignatures}), from the worker
 *       the job is dispatched to, for the Carte run Tray knows.</li>
 *   <li>{@code GET /api/v1/runs/{runId}/events}: SSE ({@code Accept: text/event-stream}) or long-poll JSON, resumed
 *       with {@code Last-Event-ID} or {@code ?from=}. Admins may read any run; a submitter only the runs of jobs it
 *       submitted (the job's {@code submittedBy}). Any other run answers 404, as an unknown one does.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/runs/{runId}/events")
class RunEventController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
  /** How long one GET may stay open waiting for events. */
  static final Duration MAX_WAIT = Duration.ofSeconds(30);
  /** An SSE comment this often while there is nothing to send, so proxies keep the connection (ADR-2). */
  static final Duration HEARTBEAT = Duration.ofSeconds(15);
  static final int MAX_BODY = 1024 * 1024;
  static final int MAX_EVENT = 16 * 1024;
  /** A line of the run's log, for keeping (CWDI-651). */
  static final String LOG_LINE = "logline";
  private static final Set<JobState> ENDED =
      EnumSet.of(JobState.FINISHED, JobState.FAILED, JobState.CANCELLED, JobState.LOST);

  private final RunEventBuffer buffer;
  private final StreamedLogs streamed;
  private final WorkerRepository workers;
  private final JobRepository jobs;
  private final PushSignatures signatures;
  private final JsonMapper json;
  private final Validator validator;

  RunEventController(RunEventBuffer buffer, StreamedLogs streamed, WorkerRepository workers, JobRepository jobs,
      PushSignatures signatures, JsonMapper json, Validator validator) {
    this.buffer = buffer;
    this.streamed = streamed;
    this.workers = workers;
    this.jobs = jobs;
    this.signatures = signatures;
    this.json = json;
    this.validator = validator;
  }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> push(@PathVariable String runId, @RequestBody byte[] raw,
      @RequestHeader(value = PushSignatures.HEADER, required = false) String signature, HttpServletRequest request) {
    if (raw.length > MAX_BODY) {
      throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "invalid_request", "An event batch can be at most 1 MiB.");
    }
    EventBatch batch = parse(raw);
    String secretHash = workers.find(batch.workerId())
        .map(w -> workers.findSigningHash(w.workerId()))
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "unknown_worker",
            "Worker " + batch.workerId() + " is not registered."));
    String why = signatures.verify(signature, secretHash, request.getMethod(), pathAndQuery(request), raw);
    if (why != null) {
      audit.warn("event push for run {} from worker={} refused: {}", runId, batch.workerId(), why);
      throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", why);
    }
    JobRow job = job(runId);
    // Only the worker the job is dispatched to, for the run Tray knows (once it knows it), may push: not a worker the
    // job was taken from, nor an earlier attempt's run.
    if (!batch.workerId().equals(job.workerId())) {
      throw new ApiException(HttpStatus.FORBIDDEN, "forbidden",
          "Job " + runId + " isn't dispatched to worker " + batch.workerId() + ".");
    }
    if (job.carteId() != null && !job.carteId().equals(batch.carteId())) {
      throw new ApiException(HttpStatus.FORBIDDEN, "forbidden",
          "Job " + runId + " is Carte run " + job.carteId() + " on this worker, not " + batch.carteId() + ".");
    }
    List<RunEvent> events = batch.events().stream()
        .map(e -> new RunEvent(0, runId, e.at(), e.kind(), e.source(), e.data()))
        .toList();
    List<RunEvent> live = new java.util.ArrayList<>(events.size());
    int lines = 0;
    for (RunEvent e : events) {
      if (LOG_LINE.equals(e.kind())) {
        lines++; // a line of the run's log for keeping (CWDI-651): never in the live stream; a long one is cut
        continue;
      }
      // Tray holds up to RunEventBuffer.MAX_EVENTS per run in memory: each must stay small.
      if (json.writeValueAsBytes(e).length > MAX_EVENT) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
            "An event can be at most " + MAX_EVENT / 1024 + " KiB; shorten its data.");
      }
      live.add(e);
    }
    // the lines first: an end in the live events may have the log fetched at once
    streamed.accept(batch.workerId(), batch.carteId(), events);
    return Map.of("accepted", buffer.push(runId, live) + lines);
  }

  @GetMapping
  void stream(@PathVariable String runId, @RequestParam(defaultValue = "0") long from,
      @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
      @RequestHeader(value = "Accept", defaultValue = MediaType.APPLICATION_JSON_VALUE) String accept,
      Authentication auth, HttpServletResponse response) throws IOException, InterruptedException {
    JobRow job = job(runId);
    if (!TrayRoles.isAdmin(auth) && !auth.getName().equals(job.submittedBy())) {
      // Not the job's submitter: answered as for a run that doesn't exist, so run ids can't be probed.
      throw unknownRun(runId);
    }
    long fromSeq = resumeFrom(from, lastEventId);
    boolean sse = accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
    if (!buffer.has(runId)) {
      if (ENDED.contains(job.state())) {
        // Ended, and its events are no longer kept (or Tray restarted since): nothing more will come.
        finished(sse, response);
        return;
      }
      buffer.open(runId); // queued or running: wait for its first events
    }
    if (sse) {
      sse(runId, fromSeq, response);
    } else {
      Slice s = buffer.read(runId, fromSeq, MAX_WAIT);
      response.setContentType(MediaType.APPLICATION_JSON_VALUE);
      response.setCharacterEncoding("UTF-8");
      response.getWriter().write(json.writeValueAsString(Map.of("events", s.events(), "ended", s.ended())));
    }
  }

  /**
   * Streams events as they arrive, for up to {@link #MAX_WAIT}, then closes so the client resumes with
   * {@code Last-Event-ID}. A stream that has ended with nothing left to send answers 204, which tells an
   * EventSource to stop reconnecting.
   */
  private void sse(String runId, long fromSeq, HttpServletResponse response) throws IOException, InterruptedException {
    long deadline = System.nanoTime() + MAX_WAIT.toNanos();
    Slice first = buffer.read(runId, fromSeq, min(HEARTBEAT, deadline));
    if (first.events().isEmpty() && first.ended()) {
      response.setStatus(HttpServletResponse.SC_NO_CONTENT);
      return;
    }
    response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
    response.setCharacterEncoding("UTF-8");
    response.setHeader("Cache-Control", "no-cache");
    response.setHeader("X-Accel-Buffering", "no");
    PrintWriter out = response.getWriter();
    Slice s = first;
    long next = fromSeq;
    while (true) {
      if (s.events().isEmpty()) {
        out.write(": heartbeat\n\n");
      }
      for (RunEvent e : s.events()) {
        out.write("id: " + e.seq() + "\nevent: " + e.kind() + "\ndata: " + json.writeValueAsString(e) + "\n\n");
        next = e.seq() + 1;
      }
      out.flush();
      if (out.checkError() || s.ended() || System.nanoTime() >= deadline) {
        return;
      }
      s = buffer.read(runId, next, min(HEARTBEAT, deadline));
    }
  }

  private void finished(boolean sse, HttpServletResponse response) throws IOException {
    if (sse) {
      response.setStatus(HttpServletResponse.SC_NO_CONTENT);
      return;
    }
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setCharacterEncoding("UTF-8");
    response.getWriter().write(json.writeValueAsString(Map.of("events", List.of(), "ended", true)));
  }

  // ------------------------------------------------------------------ helpers

  private EventBatch parse(byte[] raw) {
    EventBatch batch;
    try {
      batch = json.readValue(raw, EventBatch.class);
    } catch (RuntimeException e) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "The body isn't a valid event batch.");
    }
    Set<ConstraintViolation<EventBatch>> problems = batch == null ? Set.of() : validator.validate(batch);
    if (batch == null || !problems.isEmpty()) {
      Map<String, String> byField = new LinkedHashMap<>();
      problems.forEach(p -> byField.put(p.getPropertyPath().toString(), p.getMessage()));
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", "The event batch is invalid: " + byField);
    }
    return batch;
  }

  /** The path the worker signed: the request's path below the servlet context, with its query. */
  private static String pathAndQuery(HttpServletRequest request) {
    String path = request.getRequestURI().substring(request.getContextPath().length());
    return request.getQueryString() == null ? path : path + "?" + request.getQueryString();
  }

  /** The job a run id names; a run id is its Tray job id. 404 for anything else. */
  private JobRow job(String runId) {
    try {
      if (UUID.fromString(runId).toString().equalsIgnoreCase(runId)) {
        return jobs.find(runId.toLowerCase()).orElseThrow(() -> unknownRun(runId));
      }
    } catch (IllegalArgumentException e) {
      // not a job id
    }
    throw unknownRun(runId);
  }

  private static ApiException unknownRun(String runId) {
    return new ApiException(HttpStatus.NOT_FOUND, "unknown_job", "No run with id " + runId + ".");
  }

  /** {@code Last-Event-ID} is the last event the client has; it wants the ones after it. */
  static long resumeFrom(long from, String lastEventId) {
    if (lastEventId != null && !lastEventId.isBlank()) {
      try {
        return Long.parseLong(lastEventId.trim()) + 1;
      } catch (NumberFormatException ignored) {
        // not ours: fall back to ?from=
      }
    }
    return Math.max(0, from);
  }

  private static Duration min(Duration d, long deadlineNanos) {
    long left = deadlineNanos - System.nanoTime();
    return Duration.ofNanos(Math.max(0, Math.min(d.toNanos(), left)));
  }
}

package io.github.rmansoor.tray.api;

import io.github.rmansoor.tray.api.Dtos.EventBatch;
import io.github.rmansoor.tray.events.RunEvent;
import io.github.rmansoor.tray.events.RunEventBuffer;
import io.github.rmansoor.tray.jobs.JobRepository;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.security.TrayRoles;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
 * Live run events (CWDI-209):
 *
 * <ul>
 *   <li>{@code POST /api/v1/runs/{runId}/events} — worker pushes a batch; authenticated as WORKER.
 *   <li>{@code GET  /api/v1/runs/{runId}/events} — subscriber reads as SSE or long-poll; authenticated as ADMIN or
 *       SUBMITTER (any holder of the submit token, same access as {@code GET /jobs/{id}}).
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/runs/{runId}/events")
class RunEventController {

  private static final Logger log = LoggerFactory.getLogger(RunEventController.class);

  private final RunEventBuffer buffer;
  private final WorkerRepository workers;
  private final JobRepository jobs;
  private final JsonMapper json;

  RunEventController(RunEventBuffer buffer, WorkerRepository workers, JobRepository jobs, JsonMapper json) {
    this.buffer = buffer;
    this.workers = workers;
    this.jobs = jobs;
    this.json = json;
  }

  /**
   * Worker pushes a batch of events. The request body must not contain {@code rows} events (rejected by
   * {@code @Pattern} on {@link Dtos.PushedEvent#kind}).
   */
  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> push(
      @PathVariable String runId,
      @Valid @RequestBody EventBatch batch) {

    workers.find(batch.workerId())
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "unknown_worker",
            "Worker " + batch.workerId() + " is not registered."));

    // Verify the job exists and that this worker matches the one Tray dispatched.
    jobs.find(runId).ifPresent(job -> {
      if (job.workerId() != null && !job.workerId().equals(batch.workerId())) {
        throw new ApiException(HttpStatus.FORBIDDEN, "forbidden",
            "Job " + runId + " was not dispatched to worker " + batch.workerId() + ".");
      }
    });

    List<RunEvent> events = batch.events().stream()
        .map(e -> new RunEvent(0, runId, e.at(), e.kind(), e.source(), e.data()))
        .toList();

    long accepted = buffer.push(runId, events);
    return Map.of("accepted", events.size());
  }

  /**
   * Serves a run's event stream as SSE ({@code Accept: text/event-stream}) or long-poll (JSON). Blocks up to 30 s
   * when no events are ready. The {@code from} parameter (or {@code Last-Event-ID} header) is the inclusive lower
   * bound on the sequence number to return.
   *
   * <p>Access: admins and any holder of the submit token (consistent with {@code GET /jobs/{id}}).
   */
  @GetMapping
  void stream(
      @PathVariable String runId,
      @RequestParam(defaultValue = "0") long from,
      @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
      @RequestHeader(value = "Accept", defaultValue = "application/json") String accept,
      Authentication auth,
      HttpServletResponse response) throws IOException, InterruptedException {

    // Access control: admin always; submitter for any job (matches GET /jobs/{id} access).
    if (!TrayRoles.isAdmin(auth)) {
      boolean known = buffer.submittedBy(runId) != null
          || jobs.find(runId).isPresent();
      if (!known) {
        throw new ApiException(HttpStatus.NOT_FOUND, "unknown_job", "No run with id " + runId + ".");
      }
    }

    long fromSeq = resolveFrom(from, lastEventId);
    boolean sse = accept.contains("text/event-stream");

    List<RunEvent> events = buffer.poll(runId, fromSeq);

    if (sse) {
      response.setContentType("text/event-stream");
      response.setCharacterEncoding("UTF-8");
      response.setHeader("Cache-Control", "no-cache");
      response.setHeader("X-Accel-Buffering", "no");
      PrintWriter writer = response.getWriter();
      if (events.isEmpty()) {
        writer.write(": heartbeat\n\n");
      } else {
        for (RunEvent ev : events) {
          writer.write("id: " + ev.seq() + "\n");
          writer.write("event: " + ev.kind() + "\n");
          writer.write("data: " + json.writeValueAsString(ev) + "\n\n");
        }
      }
      writer.flush();
    } else {
      response.setContentType(MediaType.APPLICATION_JSON_VALUE);
      response.setCharacterEncoding("UTF-8");
      response.getWriter().write(json.writeValueAsString(Map.of("events", events)));
      response.getWriter().flush();
    }
  }

  // ------------------------------------------------- helpers

  private static long resolveFrom(long paramFrom, String lastEventId) {
    if (lastEventId != null && !lastEventId.isBlank()) {
      try {
        return Long.parseLong(lastEventId.trim()) + 1;
      } catch (NumberFormatException ignored) {
        // fall through to paramFrom
      }
    }
    return paramFrom;
  }
}

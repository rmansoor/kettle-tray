package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Tray's signed calls to a worker's {@code POST /kettle/trayRestart/} (CWDI-459): restart it in place, or ask whether
 * it answers. They go to the worker's address whatever Tray thinks of it, so an OFFLINE worker that still answers can
 * be restarted. The signature carries a time and a nonce, each accepted once by the worker, so a call can't be sent
 * again.
 */
@Component
public class WorkerRestartCall {

  private static final WorkerRunCall.Question RESTART = new WorkerRunCall.Question("restart", "worker_restart",
      RegistryService.WORKER_RESTART, "/kettle/trayRestart/", "CWDI-459", 4 * 1024, true);
  private static final Duration RESTART_LIMIT = Duration.ofSeconds(10);
  private static final Duration PING_LIMIT = Duration.ofSeconds(2);

  private final WorkerRunCall worker;

  WorkerRestartCall(WorkerRunCall worker) {
    this.worker = worker;
  }

  /** The worker is asked to restart; the runs it stops. 409 already_restarting while a restart is under way. */
  public int restart(String workerId, String requestedBy) {
    WorkerRunCall.Ready ready = ready(workerId);
    WorkerRunCall.Reply r = worker.call(RESTART, ready, Map.of("action", "restart", "requestedBy", requestedBy),
        RESTART_LIMIT);
    String error = r.answer() == null ? "" : r.answer().path("error").asString("");
    if (r.status() == 202 && r.answer() != null && r.answer().path("stopping").isInt()) {
      return r.answer().path("stopping").asInt();
    }
    if (r.status() == 409 && error.equals("already_restarting")) {
      throw alreadyRestarting();
    }
    throw refused(r.status(), error);
  }

  /** Whether the worker answers its restart call now, and whether it is restarting. */
  public Ping ping(String workerId) {
    WorkerRunCall.Ready ready = ready(workerId);
    WorkerRunCall.Reply r;
    try {
      r = worker.call(RESTART, ready, Map.of("action", "ping"), PING_LIMIT);
    } catch (ApiException e) {
      return new Ping(false, false, e.getMessage());
    }
    if (r.status() == 200 && r.answer() != null && r.answer().path("ok").asBoolean(false)) {
      return new Ping(true, r.answer().path("restarting").asBoolean(false), null);
    }
    return new Ping(false, false, refused(r.status(), r.answer() == null ? ""
        : r.answer().path("error").asString("")).getMessage());
  }

  public record Ping(boolean reachable, boolean restarting, String why) {}

  private WorkerRunCall.Ready ready(String workerId) {
    try {
      return worker.ready(RESTART, workerId);
    } catch (ApiException e) {
      if (e.code().equals("worker_restart_unsupported")) {
        throw new ApiException(HttpStatus.CONFLICT, "worker_restart_unsupported", "This worker can't be restarted "
            + "from Tray: update the Tray plugin on it (it needs CWDI-459).");
      }
      throw e;
    }
  }

  public static ApiException alreadyRestarting() {
    return new ApiException(HttpStatus.CONFLICT, "already_restarting", "This worker is already restarting.");
  }

  private static ApiException refused(int status, String error) {
    if (status == 401) {
      return new ApiException(HttpStatus.CONFLICT, "worker_restart_unavailable", error.equals("unauthorized")
          ? "The worker refused Tray's signature; check that both clocks agree."
          : "The worker's Carte engine is older than its Tray plugin and asks for a Carte login.");
    }
    if (status == 404) {
      return new ApiException(HttpStatus.CONFLICT, "worker_restart_unsupported", "This worker can't be restarted "
          + "from Tray: update the Tray plugin on it (it needs CWDI-459).");
    }
    return new ApiException(HttpStatus.CONFLICT, "worker_restart_unavailable",
        "The worker didn't take the restart: it answered HTTP " + status + ".");
  }
}

package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerAddressRefused;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import io.github.rmansoor.tray.runs.RunRepository;
import io.github.rmansoor.tray.runs.RunRepository.RunRow;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fetches part of a run's log from its worker's {@code POST /kettle/trayLog/} (CWDI-230). The call is signed with the
 * worker secret (CWDI-217) and never carries the shared {@code tray.carte.*} login. It goes through the
 * {@link WorkerDialer}, so only the checked address is dialled and no redirect is followed.
 *
 * <p>Logs can hold SQL, host names and passwords. The text goes to the caller and nowhere else: it is never stored or
 * logged, and nothing a worker answers is quoted in an error. Every refusal is a 404 or 409 with its own code; a 5xx
 * would reach the Tray page as a generic failure, because Pentaho Server's proxy replaces those.
 */
@Component
public class RunLogClient {

  private static final Logger log = LoggerFactory.getLogger(RunLogClient.class);
  /** With the trailing slash: Carte redirects the bare path. */
  public static final String PATH = "/kettle/trayLog/";
  /** The most log text the worker's plugin puts in one answer, in UTF-8 bytes. */
  static final int MAX_TEXT = 256 * 1024;
  /** The most Tray reads of an answer. JSON writes one byte of text as up to six, so this fits any honest answer. */
  static final int MAX_ANSWER = 6 * MAX_TEXT + 4096;

  private final RunRepository runs;
  private final WorkerRepository workers;
  private final WorkerDialer dialer;
  private final JsonMapper json;
  private final Clock clock;
  private final boolean allowHttp;
  private final Duration timeout;
  /** Ends calls that take too long. The dialer's own timeouts only limit the wait for the next bytes. */
  private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "run-log-deadlines");
    t.setDaemon(true);
    return t;
  });

  RunLogClient(RunRepository runs, WorkerRepository workers, WorkerDialer dialer, JsonMapper json, Clock clock,
      TrayProperties props) {
    this.runs = runs;
    this.workers = workers;
    this.dialer = dialer;
    this.json = json;
    this.clock = clock;
    this.allowHttp = props.runs().logAllowHttp();
    this.timeout = props.runs().logTimeout();
    if (allowHttp) {
      log.warn("tray.runs.log-allow-http is on: run logs from http:// workers travel unencrypted, and anyone on that "
          + "network path can read them");
    }
  }

  @PreDestroy
  void close() {
    deadlines.shutdownNow();
  }

  /** @param fromLine the previous answer's {@code nextLine}, or 0 for the end of the log */
  public RunLog read(String workerId, String carteId, int fromLine) {
    RunRow run = runs.find(workerId, carteId).orElseThrow(() ->
        new ApiException(HttpStatus.NOT_FOUND, "unknown_run", "Tray knows no such run on this worker."));
    WorkerRow worker = workers.find(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    if (!worker.approved() || worker.state() == WorkerState.DEREGISTERED) {
      throw conflict("invalid_state", "Worker " + workerId
          + (worker.approved() ? " has deregistered" : " isn't approved") + ", so Tray doesn't ask it for logs.");
    }
    String secretHash = worker.can(RegistryService.RUN_LOG) ? workers.findSecretHash(workerId) : null;
    if (secretHash == null) {
      throw conflict("run_log_unsupported", "This worker doesn't offer run logs to Tray: its Tray plugin is older "
          + "than CWDI-230, or its address is http:// and log_allow_http isn't on there.");
    }
    WorkerTarget target;
    try {
      target = dialer.target(worker.advertisedUrl());
    } catch (WorkerAddressRefused e) {
      throw unreachable(e.getMessage());
    }
    if (!allowHttp && !"https".equalsIgnoreCase(target.baseUri().getScheme())) {
      throw conflict("run_log_http_refused", "The worker's address isn't https, and Tray doesn't fetch run logs "
          + "unencrypted unless tray.runs.log-allow-http=true.");
    }
    return fetch(target, secretHash, run, fromLine);
  }

  private RunLog fetch(WorkerTarget target, String secretHash, RunRow run, int fromLine) {
    byte[] body = json.writeValueAsString(
        Map.of("kind", run.kind(), "carteId", run.carteId(), "fromLine", fromLine)).getBytes(StandardCharsets.UTF_8);
    HttpPost post = new HttpPost(target.resolve(PATH));
    post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
    post.setHeader("Accept", "application/json");
    post.setHeader(CarteSigner.HEADER,
        CarteSigner.sign(secretHash, "POST", PATH, body, clock.instant().getEpochSecond()));
    Future<?> deadline = deadlines.schedule(post::abort, timeout.toMillis(), TimeUnit.MILLISECONDS);
    Answer answer;
    try {
      answer = dialer.execute(target, post, response -> new Answer(response.getCode(),
          response.getEntity() == null ? new byte[0] : response.getEntity().getContent().readNBytes(MAX_ANSWER + 1)));
    } catch (WorkerAddressRefused e) {
      throw unreachable(e.getMessage());
    } catch (IOException e) {
      throw unreachable(post.isAborted() ? "it didn't answer within " + timeout.toMillis() + " ms"
          : e.getClass().getSimpleName());
    } finally {
      deadline.cancel(false);
    }
    return interpret(answer);
  }

  private record Answer(int status, byte[] body) {}

  private RunLog interpret(Answer answer) {
    if (answer.body().length > MAX_ANSWER) {
      throw unavailable("the answer was too large");
    }
    JsonNode a = parse(answer.body());
    String error = a == null ? "" : a.path("error").asString("");
    switch (answer.status()) {
      case 200:
        return runLog(a);
      case 404:
        if (error.equals("not_found")) {
          throw new ApiException(HttpStatus.NOT_FOUND, "run_gone", "The worker no longer has this run or its log.");
        }
        throw unavailable("the worker has no " + PATH);
      case 401:
        // The plugin says why in JSON. Anything else is Carte asking for its own login, before the plugin is reached.
        throw unavailable(error.equals("unauthorized")
            ? "the worker refused Tray's signature; check that both clocks agree"
            : "the worker's Carte engine is older than its Tray plugin and asks for a Carte login");
      case 403:
        if (error.equals("http_refused")) {
          throw conflict("run_log_http_refused", "The worker doesn't send run logs over plain http unless "
              + "log_allow_http is on there.");
        }
        throw unavailable("the worker answered HTTP 403");
      default:
        throw unavailable("the worker answered HTTP " + answer.status());
    }
  }

  /** Only the fields of the contract, each with the type it must have; anything else from the worker is dropped. */
  private static RunLog runLog(JsonNode a) {
    if (a == null || !a.path("text").isString() || !a.path("nextLine").isInt() || a.path("nextLine").asInt() < 0
        || !a.path("truncated").isBoolean() || !a.path("more").isBoolean() || !a.path("running").isBoolean()) {
      throw unavailable("the answer wasn't a run log");
    }
    String text = a.path("text").asString();
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT) {
      throw unavailable("the answer was too large");
    }
    return new RunLog(text, a.path("nextLine").asInt(), a.path("truncated").asBoolean(), a.path("more").asBoolean(),
        a.path("running").asBoolean());
  }

  /** The JSON object, or null. The parser's message is dropped: it could quote the log. */
  private JsonNode parse(byte[] body) {
    try {
      JsonNode n = json.readTree(body);
      return n != null && n.isObject() ? n : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static ApiException unavailable(String why) {
    return conflict("run_log_unavailable", "The run's log isn't available: " + why + ".");
  }

  private static ApiException unreachable(String why) {
    return conflict("worker_unreachable", "Tray couldn't get the log from the worker: " + why + ".");
  }

  private static ApiException conflict(String code, String message) {
    return new ApiException(HttpStatus.CONFLICT, code, message);
  }
}

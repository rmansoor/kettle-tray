package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerAddressRefused;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.WorkerRepository;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import io.github.rmansoor.tray.runs.RunRepository;
import io.github.rmansoor.tray.runs.RunRepository.RunRow;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.ConnectTimeoutException;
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
 * Asks a run's worker something about the run, with a signed call (CWDI-230, CWDI-247). The call is signed with the
 * worker secret (CWDI-217) and never carries the shared {@code tray.carte.*} login. It goes through the
 * {@link WorkerDialer}, so only the checked address is dialled and no redirect is followed.
 *
 * <p>Answers can hold what a person typed, SQL, host names and passwords. They go to the caller and nowhere else:
 * nothing is logged, only {@link LogFetcher} stores anything, and nothing a worker answers is quoted in an error. Every refusal is a 404 or 409 with
 * its own code; a 5xx would reach the Tray page as a generic failure, because Pentaho Server's proxy replaces those.
 */
@Component
class WorkerRunCall {

  private static final Logger log = LoggerFactory.getLogger(WorkerRunCall.class);

  /**
   * One kind of question.
   *
   * @param what       what is asked for, in messages: "log"
   * @param code       the start of its error codes: "run_log"
   * @param capability what the worker must advertise
   * @param path       with the trailing slash: Carte redirects the bare path
   * @param since      the story the worker's plugin needs
   * @param maxAnswer  the most bytes Tray reads of an answer
   * @param changes    it changes the run, instead of reading what people wrote. The signature protects it on its own,
   *                   as it does for trayRun and trayStop, so it needs no https; and when the worker was asked but
   *                   didn't answer, nobody knows whether it did it
   */
  record Question(String what, String code, String capability, String path, String since, int maxAnswer,
      boolean changes) {

    Question(String what, String code, String capability, String path, String since, int maxAnswer) {
      this(what, code, capability, path, since, maxAnswer, false);
    }

    ApiException unavailable(String why) {
      return conflict(code + "_unavailable", "Tray can't get at the run's " + what + ": " + why + ".");
    }
  }

  private final RunRepository runs;
  private final WorkerRepository workers;
  private final WorkerDialer dialer;
  private final JsonMapper json;
  private final Clock clock;
  private final boolean allowHttp;
  private final Duration timeout;
  /** Ends calls that take too long. The dialer's own timeouts only limit the wait for the next bytes. */
  private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "worker-run-deadlines");
    t.setDaemon(true);
    return t;
  });

  WorkerRunCall(RunRepository runs, WorkerRepository workers, WorkerDialer dialer, JsonMapper json, Clock clock,
      TrayProperties props) {
    this.runs = runs;
    this.workers = workers;
    this.dialer = dialer;
    this.json = json;
    this.clock = clock;
    this.allowHttp = props.runs().logAllowHttp();
    this.timeout = props.runs().logTimeout();
    if (allowHttp) {
      log.warn("tray.runs.log-allow-http is on: run logs and details from http:// workers travel unencrypted, "
          + "and anyone on that network path can read them");
    }
  }

  @PreDestroy
  void close() {
    deadlines.shutdownNow();
  }

  /**
   * The worker's answer, a JSON object. The caller checks its fields.
   *
   * @param more what the body holds besides the run's kind and id
   */
  JsonNode ask(Question q, String workerId, String carteId, Map<String, Object> more) {
    RunRow run = runs.find(workerId, carteId).orElseThrow(() ->
        new ApiException(HttpStatus.NOT_FOUND, "unknown_run", "Tray knows no such run on this worker."));
    WorkerRow worker = workers.find(workerId).orElseThrow(() -> ApiException.unknownWorker(workerId));
    if (!worker.approved() || worker.state() == WorkerState.DEREGISTERED) {
      throw conflict("invalid_state", "Worker " + workerId
          + (worker.approved() ? " has deregistered" : " isn't approved")
          + ", so Tray doesn't ask it for a run's " + q.what() + ".");
    }
    if (!worker.can(q.capability())) {
      throw conflict(q.code() + "_unsupported", "This worker doesn't offer a run's " + q.what()
          + " to Tray: its Tray plugin is older than " + q.since()
          + ", or its address is http:// and log_allow_http isn't on there.");
    }
    String secretHash = workers.findSigningHash(workerId);
    if (secretHash == null) {
      throw q.unavailable(CarteClient.NOT_HEARD + ". Try again in a few seconds");
    }
    WorkerTarget target;
    try {
      target = dialer.target(worker.advertisedUrl());
    } catch (WorkerAddressRefused e) {
      throw unreachable(q, e.getMessage());
    }
    if (!q.changes() && !allowHttp && !"https".equalsIgnoreCase(target.baseUri().getScheme())) {
      throw conflict(q.code() + "_http_refused", "The worker's address isn't https, and Tray doesn't fetch a run's "
          + q.what() + " unencrypted unless tray.runs.log-allow-http=true.");
    }
    Map<String, Object> body = new LinkedHashMap<>(more);
    body.put("kind", run.kind());
    body.put("carteId", run.carteId());
    return fetch(q, target, secretHash, body);
  }

  private JsonNode fetch(Question q, WorkerTarget target, String secretHash, Map<String, Object> ask) {
    byte[] body = json.writeValueAsString(ask).getBytes(StandardCharsets.UTF_8);
    HttpPost post = new HttpPost(target.resolve(q.path()));
    post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
    post.setHeader("Accept", "application/json");
    post.setHeader(CarteSigner.HEADER,
        CarteSigner.sign(secretHash, "POST", q.path(), body, clock.instant().getEpochSecond()));
    Future<?> deadline = deadlines.schedule(post::abort, timeout.toMillis(), TimeUnit.MILLISECONDS);
    Answer answer;
    try {
      answer = dialer.execute(target, post, response -> new Answer(response.getCode(),
          response.getEntity() == null ? new byte[0] : response.getEntity().getContent().readNBytes(q.maxAnswer() + 1)));
    } catch (WorkerAddressRefused e) {
      throw unreachable(q, e.getMessage());
    } catch (ConnectTimeoutException | ConnectException | NoRouteToHostException | UnknownHostException e) {
      throw unreachable(q, e.getClass().getSimpleName());
    } catch (IOException e) {
      if (q.changes()) {
        throw conflict(q.code() + "_unknown", "The worker was asked but didn't answer, so Tray can't say whether it did "
            + "it. The run's state shows it soon.");
      }
      throw unreachable(q, post.isAborted() ? "it didn't answer within " + timeout.toMillis() + " ms"
          : e.getClass().getSimpleName());
    } finally {
      deadline.cancel(false);
    }
    return interpret(q, answer);
  }

  private record Answer(int status, byte[] body) {}

  private JsonNode interpret(Question q, Answer answer) {
    if (answer.body().length > q.maxAnswer()) {
      throw q.unavailable("the answer was too large");
    }
    JsonNode a = parse(answer.body());
    String error = a == null ? "" : a.path("error").asString("");
    switch (answer.status()) {
      case 200:
        if (a == null) {
          throw q.unavailable("the answer wasn't readable");
        }
        return a;
      case 404:
        if (error.equals("not_found")) {
          throw new ApiException(HttpStatus.NOT_FOUND, "run_gone", "The worker no longer has this run.");
        }
        if (error.equals("no_such_sub_run")) {
          throw new ApiException(HttpStatus.NOT_FOUND, "no_such_sub_run", "The worker knows nothing of that entry: it "
              + "hasn't run, ran elsewhere, or its figures are gone.");
        }
        throw q.unavailable("the worker has no " + q.path());
      case 401:
        // The plugin says why in JSON. Anything else is Carte asking for its own login, before the plugin is reached.
        throw q.unavailable(error.equals("unauthorized")
            ? "the worker refused Tray's signature; check that both clocks agree"
            : "the worker's Carte engine is older than its Tray plugin and asks for a Carte login");
      case 403:
        if (error.equals("http_refused")) {
          throw conflict(q.code() + "_http_refused", "The worker doesn't send a run's " + q.what()
              + " over plain http unless log_allow_http is on there.");
        }
        throw q.unavailable("the worker answered HTTP 403");
      default:
        throw q.unavailable("the worker answered HTTP " + answer.status());
    }
  }

  /** The JSON object, or null. The parser's message is dropped: it could quote the answer. */
  private JsonNode parse(byte[] body) {
    try {
      JsonNode n = json.readTree(body);
      return n != null && n.isObject() ? n : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static ApiException unreachable(Question q, String why) {
    return conflict("worker_unreachable", "Tray couldn't get the run's " + q.what() + " from the worker: " + why + ".");
  }

  private static ApiException conflict(String code, String message) {
    return new ApiException(HttpStatus.CONFLICT, code, message);
  }
}

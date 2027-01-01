package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerAddressRefused;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import io.github.rmansoor.tray.registry.WorkerRepository.WorkerRow;
import io.github.rmansoor.tray.registry.WorkerState;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls a worker's {@code POST /kettle/trayRun} (the Tray Carte plugin, CWDI-189) through the {@link WorkerDialer},
 * so only the address CWDI-183 checked is ever dialled.
 */
@Component
public class CarteClient {

  /** With the trailing slash: Carte mounts each servlet as a context and redirects the bare path. */
  public static final String PATH = "/kettle/trayRun/";
  /** Stops a run by Carte id, signed like trayRun (CWDI-217). */
  public static final String STOP_PATH = "/kettle/trayStop/";
  /** Enough for any answer trayRun gives; a longer body is cut, not read into memory. */
  private static final int MAX_ANSWER = 16 * 1024;

  /** What happened when Tray asked a worker to start a job. */
  public sealed interface Outcome {}

  /** The worker started it. */
  public record Started(String carteId, String name) implements Outcome {}

  /** The job itself is wrong (400): no worker will start it, so it fails now. */
  public record Rejected(String message) implements Outcome {}

  /**
   * This worker didn't start it (refused, missing file, unreachable): another worker may.
   *
   * @param workerFault the worker itself failed: it couldn't be reached or broke while starting the run. Counts
   *     toward resting it (CWDI-335); a refusal over settings, an address or a missing file doesn't.
   * @param setting Tray's own settings keep it from using the worker (CWDI-328): an administrator has to change them,
   *     so the job waits for that rather than for the worker
   */
  public record Refused(String message, boolean workerFault, boolean setting) implements Outcome {
    public Refused(String message) {
      this(message, false, false);
    }

    public Refused(String message, boolean workerFault) {
      this(message, workerFault, false);
    }

    static Refused bySetting(String message) {
      return new Refused(message, false, true);
    }
  }

  /**
   * The worker read the pipeline and can't start it (422 {@code cannot_start}, CWDI-387): a step plugin is missing, it
   * doesn't parse, or its steps failed to initialize. Another worker would most likely fail the same way, so the job
   * fails now, and the worker isn't to blame.
   *
   * @param code the worker's reason when Tray knows it, else {@link #CANNOT_START}
   * @param types for {@code start_connector_off} (CWBA-817) and {@code start_connector_unavailable} (CWBA-818): the
   *     connector types the worker doesn't have; else empty
   */
  public record CannotStart(String code, String message, java.util.List<String> types) implements Outcome {
    public CannotStart(String code, String message) {
      this(code, message, java.util.List.of());
    }
  }

  /** The reasons a worker gives for {@link CannotStart} (CWDI-387, CWBA-817, CWBA-818). */
  public static final java.util.Set<String> CANNOT_START_REASONS =
      java.util.Set.of("start_missing_plugin", "start_cannot_load", "start_steps_failed", "start_connector_off",
          "start_connector_unavailable");

  /** The worker's reason for a connection whose connector type it took back (CWBA-817). */
  public static final String CONNECTOR_OFF = "start_connector_off";

  /** The worker's reason for a connector type it lacks and couldn't fetch from the run's server (CWBA-818). */
  public static final String CONNECTOR_UNAVAILABLE = "start_connector_unavailable";

  /** For a reason Tray doesn't know yet: the job still fails plainly. */
  public static final String CANNOT_START = "run_cannot_start";

  /**
   * The worker is shutting down and takes no new jobs (503 {@code shutting_down}, CWDI-181). Nothing is wrong with
   * the job or the worker, so unlike {@link Refused} the worker may be given the job again once it is back.
   */
  public record ShuttingDown(String message) implements Outcome {}

  /**
   * The worker couldn't reach the Pentaho Server to get the run (503 {@code server_unreachable}). That may pass, so the
   * worker is asked again after a pause.
   */
  public record ServerUnreachable() implements Outcome {}

  /**
   * The Pentaho Server was busy (CWDI-435): over its limit, it asked to try again after {@code retryAfterSeconds}. The
   * worker says so in its 503 {@code server_unreachable} answer with {@code busy: true}, which older Trays read as
   * unreachable. Nothing is down, so this starts no give-up clock.
   */
  public record ServerBusy(int retryAfterSeconds) implements Outcome {}

  /**
   * The worker's memory is high, and it takes no new runs for now (503 {@code memory_high}, CWDI-445). Nothing is wrong
   * with the job or the worker: Tray leaves the worker alone for {@code retryAfterSeconds} and doesn't count the try.
   */
  public record MemoryHigh(int retryAfterSeconds, String message) implements Outcome {}

  /**
   * No answer in time after the request was sent: the worker may have started it. Tray keeps the job dispatched
   * and learns the truth from the worker's heartbeat, rather than risk running it twice.
   */
  public record Unknown(String message) implements Outcome {}

  private final WorkerDialer dialer;
  private final CarteLogin login;
  private final JsonMapper json;
  private final io.github.rmansoor.tray.registry.WorkerRepository workers;
  private final java.time.Clock clock;

  public CarteClient(WorkerDialer dialer, CarteLogin login, JsonMapper json,
      io.github.rmansoor.tray.registry.WorkerRepository workers, java.time.Clock clock) {
    this.dialer = dialer;
    this.login = login;
    this.json = json;
    this.workers = workers;
    this.clock = clock;
  }

  static final String NOT_HEARD = "Tray can't sign calls to this worker until its next report, because Tray has just "
      + "started or the worker's secret was reset";

  /** Tray can't sign calls to this worker yet, but can after its next heartbeat. One that sends none is soon stale. */
  boolean mustWaitFor(WorkerRow w) {
    return CarteLogin.signs(w) && w.state().isLive() && w.state() != WorkerState.STALE
        && workers.findSigningHash(w.workerId()) == null;
  }

  /** How to authenticate to a worker: its secret's hash to sign with, or the shared login; or why neither works. */
  private record Access(WorkerRow worker, String dialled, String signingHash, String problem, boolean bySetting) {
    Access(WorkerRow worker, String dialled, String signingHash, String problem) {
      this(worker, dialled, signingHash, problem, false);
    }
  }

  private Access access(String workerId, String advertisedUrl) {
    WorkerRow w = workers.find(workerId).orElse(null);
    if (w == null) {
      return new Access(null, advertisedUrl, null, "Tray no longer knows this worker, so it can't sign in to it");
    }
    if (!CarteLogin.signs(w)) {
      // Tray's own login settings (CWDI-236): only an administrator can change them
      return new Access(w, advertisedUrl, null, login.problem(w, advertisedUrl), true);
    }
    // Never fall back to the login (CWDI-236): a worker that checks signatures has no use for it.
    String hash = workers.findSigningHash(workerId);
    return new Access(w, advertisedUrl, hash, hash == null ? NOT_HEARD
        : null);
  }

  /** Signs the request for a worker that can check it (CWDI-217); any other gets the shared login, where allowed. */
  private void authorize(HttpRequest request, Access access, String method, String pathAndQuery, byte[] body) {
    if (access.signingHash() != null) {
      request.setHeader(CarteSigner.HEADER,
          CarteSigner.sign(access.signingHash(), method, pathAndQuery, body, clock.instant().getEpochSecond()));
    } else {
      login.addTo(request, access.worker(), access.dialled());
    }
  }

  /**
   * What a worker needs to fetch a run from the Pentaho Server.
   *
   * @param attempt the job's dispatch number, which the worker signs: no two dispatches of a run have the same
   */
  public record ServerStart(String runId, int attempt, String serverUrl) {}

  public Outcome start(String workerId, String advertisedUrl, String trayJobId, String kind, String sourceType, String path,
      String repository, Map<String, String> parameters, Map<String, String> variables, ServerStart server) {
    return start(workerId, advertisedUrl, trayJobId, kind, sourceType, path, repository, parameters, variables, server, 0);
  }

  /** @param memoryLimitMb the run's memory limit for the worker's memory guard (CWDI-444); 0 for none */
  public Outcome start(String workerId, String advertisedUrl, String trayJobId, String kind, String sourceType, String path,
      String repository, Map<String, String> parameters, Map<String, String> variables, ServerStart server,
      int memoryLimitMb) {
    return start(workerId, advertisedUrl, trayJobId, kind, sourceType, path, repository, parameters, variables, server,
        memoryLimitMb, false);
  }

  /**
   * @param memoryLimitMb the run's memory limit for the worker's memory guard (CWDI-444); 0 for none
   * @param keepLog       Tray keeps the run's log: the worker streams its lines (CWDI-651)
   */
  public Outcome start(String workerId, String advertisedUrl, String trayJobId, String kind, String sourceType, String path,
      String repository, Map<String, String> parameters, Map<String, String> variables, ServerStart server,
      int memoryLimitMb, boolean keepLog) {
    WorkerTarget target;
    try {
      target = dialer.target(advertisedUrl);
    } catch (WorkerAddressRefused e) {
      return Refused.bySetting(e.getMessage());
    }
    Map<String, Object> source = new LinkedHashMap<>();
    source.put("type", sourceType);
    if (server == null) {
      source.put("path", path); // a server run's path is only for lists
    }
    if (repository != null) {
      source.put("repository", repository);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("trayJobId", trayJobId);
    body.put("kind", kind);
    body.put("source", source);
    if (server == null) {
      body.put("parameters", parameters);
      body.put("variables", variables);
    } else {
      body.put("runId", server.runId());
      body.put("attempt", server.attempt());
      body.put("serverUrl", server.serverUrl());
    }
    if (memoryLimitMb > 0) {
      body.put("memoryLimitMb", memoryLimitMb); // a worker without the guard ignores it
    }
    if (keepLog) {
      body.put("keepLog", true); // a worker that can't stream its log ignores it (CWDI-651)
    }

    Access access = access(workerId, advertisedUrl);
    if (access.problem() != null) {
      return access.bySetting() ? Refused.bySetting(access.problem()) : new Refused(access.problem());
    }
    byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
    HttpPost post = new HttpPost(target.resolve(PATH));
    post.setEntity(new org.apache.hc.core5.http.io.entity.ByteArrayEntity(bytes, ContentType.APPLICATION_JSON));
    post.setHeader("Accept", "application/json");
    authorize(post, access, "POST", PATH, bytes);
    try {
      return dialer.execute(target, post, response -> {
        int status = response.getCode();
        String text = response.getEntity() == null ? "" : read(response.getEntity().getContent());
        return classify(status, text, access.signingHash() != null, server != null);
      });
    } catch (WorkerAddressRefused e) {
      return Refused.bySetting(e.getMessage());
    } catch (ConnectTimeoutException | ConnectException | NoRouteToHostException
        | UnknownHostException e) {
      return new Refused("the worker can't be reached: " + e.getClass().getSimpleName(), true);
    } catch (SocketTimeoutException e) {
      return new Unknown("the worker didn't answer in time; waiting for its heartbeat");
    } catch (IOException e) {
      return new Unknown("the connection to the worker broke: " + e.getClass().getSimpleName());
    }
  }

  /**
   * Asks the worker to stop a run: through the signed {@code trayStop} when its plugin has it (CWDI-217), otherwise
   * Carte's {@code stopTrans} / {@code stopJob} with the shared login (they find a run by name and id). Null when it
   * stopped; otherwise why not, for the job's record. Best effort: the caller ends the job either way.
   */
  public String stop(String workerId, String advertisedUrl, String kind, String carteName, String carteId) {
    Access access = access(workerId, advertisedUrl);
    if (access.problem() != null) {
      return access.problem() + ", so it couldn't ask Carte to stop the run";
    }
    if (access.signingHash() != null) {
      return signedStop(advertisedUrl, access, kind, carteId);
    }
    if (carteId == null || carteName == null) {
      return "Tray doesn't know the run's Carte id and name, so it couldn't ask Carte to stop it";
    }
    try {
      WorkerTarget target = dialer.target(advertisedUrl);
      String path = ("trans".equals(kind) ? "/kettle/stopTrans/" : "/kettle/stopJob/")
          + "?xml=Y&name=" + java.net.URLEncoder.encode(carteName, StandardCharsets.UTF_8)
          + "&id=" + java.net.URLEncoder.encode(carteId, StandardCharsets.UTF_8);
      org.apache.hc.client5.http.classic.methods.HttpGet get =
          new org.apache.hc.client5.http.classic.methods.HttpGet(target.resolve(path));
      login.addTo(get, access.worker(), access.dialled());
      return dialer.execute(target, get, response -> {
        String text = response.getEntity() == null ? "" : read(response.getEntity().getContent());
        if (response.getCode() == 200 && text.contains("<result>OK</result>")) {
          return null;
        }
        return "Carte didn't stop the run (HTTP " + response.getCode() + ")";
      });
    } catch (WorkerAddressRefused e) {
      return "couldn't reach the worker to stop the run: " + e.getMessage();
    } catch (IOException e) {
      return "couldn't reach the worker to stop the run: " + e.getClass().getSimpleName();
    }
  }

  private String signedStop(String advertisedUrl, Access access, String kind, String carteId) {
    if (carteId == null) {
      return "Tray doesn't know the run's Carte id, so it couldn't ask the worker to stop it";
    }
    try {
      WorkerTarget target = dialer.target(advertisedUrl);
      byte[] bytes = json.writeValueAsString(Map.of("kind", kind, "carteId", carteId)).getBytes(StandardCharsets.UTF_8);
      HttpPost post = new HttpPost(target.resolve(STOP_PATH));
      post.setEntity(new org.apache.hc.core5.http.io.entity.ByteArrayEntity(bytes, ContentType.APPLICATION_JSON));
      post.setHeader("Accept", "application/json");
      authorize(post, access, "POST", STOP_PATH, bytes);
      return dialer.execute(target, post, response -> {
        int code = response.getCode();
        if (code == 200) {
          return null;
        }
        if (code == 404) {
          return "the run had already ended on the worker";
        }
        return "the worker didn't stop the run (HTTP " + code + ")";
      });
    } catch (WorkerAddressRefused e) {
      return "couldn't reach the worker to stop the run: " + e.getMessage();
    } catch (IOException e) {
      return "couldn't reach the worker to stop the run: " + e.getClass().getSimpleName();
    }
  }

  /** The connector types a worker names (CWBA-817): ids of the form CONNECTOR_X only, at most 16. */
  static java.util.List<String> connectorTypes(JsonNode types) {
    java.util.List<String> out = new java.util.ArrayList<>();
    for (JsonNode t : types) {
      if (t.isString() && t.asString().matches("CONNECTOR_[A-Z0-9_]{1,64}") && !out.contains(t.asString()) && out.size() < 16) {
        out.add(t.asString());
      }
    }
    return java.util.List.copyOf(out);
  }

  Outcome classify(int status, String text, boolean signed, boolean serverRun) {
    JsonNode answer = parse(text);
    String message = answer != null && answer.path("message").isString() ? answer.path("message").asString() : null;
    if (status == 200) {
      String carteId = answer == null ? null : answer.path("carteId").asString(null);
      return carteId == null || carteId.isBlank()
          ? new Unknown("the worker answered 200 without a carteId")
          : new Started(carteId, answer.path("name").asString(null));
    }
    if (status == 400) {
      return new Rejected("the worker refused the job as invalid: " + (message == null ? "HTTP 400" : message));
    }
    if (status == 422 && answer != null && "cannot_start".equals(answer.path("error").asString(null))) {
      String reason = answer.path("reason").asString(null);
      String code = reason != null && CANNOT_START_REASONS.contains(reason) ? reason : CANNOT_START;
      return new CannotStart(code, "the worker can't start the run: " + (message == null ? "HTTP 422" : message),
          CONNECTOR_OFF.equals(code) || CONNECTOR_UNAVAILABLE.equals(code) ? connectorTypes(answer.path("types"))
              : java.util.List.of());
    }
    if (status == 503 && answer != null && "memory_high".equals(answer.path("error").asString(null))) {
      return new MemoryHigh(Math.max(1, Math.min(300, answer.path("retryAfterSeconds").asInt(15))),
          message == null ? "the worker's memory is high" : message);
    }
    if (status == 503 && answer != null && "shutting_down".equals(answer.path("error").asString(null))) {
      return new ShuttingDown("the worker is shutting down and takes no new jobs");
    }
    if (status == 503 && serverRun && answer != null && "server_unreachable".equals(answer.path("error").asString(null))) {
      if (answer.path("busy").asBoolean(false)) {
        return new ServerBusy(Math.max(1, Math.min(300, answer.path("retryAfterSeconds").asInt(30))));
      }
      return new ServerUnreachable();
    }
    if (status == 401 || status == 403) {
      return new Refused("the worker refused Tray's credentials (HTTP " + status + ")"
          + (message != null ? ": " + message : signed ? "; its Carte engine is older than CWDI-217 and asks for a Carte "
              + "login, which Tray doesn't send to workers that check its signature. Upgrade the engine"
              : "; check tray.carte.username"));
    }
    if (status == 404 && answer != null && "not_found".equals(answer.path("error").asString(null))) {
      return new Refused(message == null ? "not found on the worker" : message);
    }
    if (status == 404 || status == 405) {
      return new Refused("the worker has no " + PATH + " (its Tray plugin is older than CWDI-189)");
    }
    return new Refused("the worker couldn't start it (HTTP " + status + ")" + (message == null ? "" : ": " + message),
        status >= 500);
  }

  private JsonNode parse(String text) {
    try {
      JsonNode n = text == null || text.isBlank() ? null : json.readTree(text);
      return n != null && n.isObject() ? n : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static String read(InputStream in) throws IOException {
    try (in) {
      return new String(in.readNBytes(MAX_ANSWER), StandardCharsets.UTF_8);
    }
  }
}

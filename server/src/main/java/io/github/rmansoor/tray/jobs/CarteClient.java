package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.config.TrayProperties;
import io.github.rmansoor.tray.dial.WorkerDialer;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerAddressRefused;
import io.github.rmansoor.tray.dial.WorkerDialer.WorkerTarget;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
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
  /** Enough for any answer trayRun gives; a longer body is cut, not read into memory. */
  private static final int MAX_ANSWER = 16 * 1024;

  /** What happened when Tray asked a worker to start a job. */
  public sealed interface Outcome {}

  /** The worker started it. */
  public record Started(String carteId, String name) implements Outcome {}

  /** The job itself is wrong (400): no worker will start it, so it fails now. */
  public record Rejected(String message) implements Outcome {}

  /** This worker didn't start it (refused, missing file, unreachable): another worker may. */
  public record Refused(String message) implements Outcome {}

  /**
   * No answer in time after the request was sent: the worker may have started it. Tray keeps the job dispatched
   * and learns the truth from the worker's heartbeat, rather than risk running it twice.
   */
  public record Unknown(String message) implements Outcome {}

  private final WorkerDialer dialer;
  private final TrayProperties.Carte account;
  private final JsonMapper json;

  public CarteClient(WorkerDialer dialer, TrayProperties props, JsonMapper json) {
    this.dialer = dialer;
    this.account = props.carte();
    this.json = json;
  }

  public Outcome start(String advertisedUrl, String trayJobId, String kind, String sourceType, String path,
      String repository, Map<String, String> parameters, Map<String, String> variables) {
    WorkerTarget target;
    try {
      target = dialer.target(advertisedUrl);
    } catch (WorkerAddressRefused e) {
      return new Refused(e.getMessage());
    }
    Map<String, Object> source = new LinkedHashMap<>();
    source.put("type", sourceType);
    source.put("path", path);
    if (repository != null) {
      source.put("repository", repository);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("trayJobId", trayJobId);
    body.put("kind", kind);
    body.put("source", source);
    body.put("parameters", parameters);
    body.put("variables", variables);

    HttpPost post = new HttpPost(target.resolve(PATH));
    post.setEntity(new StringEntity(json.writeValueAsString(body), ContentType.APPLICATION_JSON));
    post.setHeader("Accept", "application/json");
    authorize(post);
    try {
      return dialer.execute(target, post, response -> {
        int status = response.getCode();
        String text = response.getEntity() == null ? "" : read(response.getEntity().getContent());
        return classify(status, text);
      });
    } catch (WorkerAddressRefused e) {
      return new Refused(e.getMessage());
    } catch (ConnectTimeoutException | ConnectException | NoRouteToHostException
        | UnknownHostException e) {
      return new Refused("the worker can't be reached: " + e.getClass().getSimpleName());
    } catch (SocketTimeoutException e) {
      return new Unknown("the worker didn't answer in time; waiting for its heartbeat");
    } catch (IOException e) {
      return new Unknown("the connection to the worker broke: " + e.getClass().getSimpleName());
    }
  }

  /**
   * Asks Carte to stop a run ({@code stopTrans} / {@code stopJob}, which find it by name and id). Null when Carte
   * stopped it; otherwise why not, for the job's record. Best effort: the caller ends the job either way.
   */
  public String stop(String advertisedUrl, String kind, String carteName, String carteId) {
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
      authorize(get);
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

  private void authorize(org.apache.hc.core5.http.HttpRequest request) {
    if (!account.username().isBlank()) {
      String basic = Base64.getEncoder()
          .encodeToString((account.username() + ":" + account.password()).getBytes(StandardCharsets.UTF_8));
      request.setHeader("Authorization", "Basic " + basic);
    }
  }

  Outcome classify(int status, String text) {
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
    if (status == 401 || status == 403) {
      return new Refused("Carte refused Tray's credentials (HTTP " + status + "); check tray.carte.username");
    }
    if (status == 404 && answer != null && "not_found".equals(answer.path("error").asString(null))) {
      return new Refused(message == null ? "not found on the worker" : message);
    }
    if (status == 404 || status == 405) {
      return new Refused("the worker has no " + PATH + " (its Tray plugin is older than CWDI-189)");
    }
    return new Refused("the worker couldn't start it (HTTP " + status + ")" + (message == null ? "" : ": " + message));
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

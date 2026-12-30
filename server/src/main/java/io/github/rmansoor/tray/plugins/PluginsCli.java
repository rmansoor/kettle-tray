package io.github.rmansoor.tray.plugins;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code java -jar tray-server.jar plugins <command>} (CWDI-366): a client of a running Tray's plugin API, for scripts
 * and CI. It never starts a server.
 *
 * <pre>
 * plugins upload &lt;id-version.hpk&gt;           upload a package
 * plugins packages                          list the packages
 * plugins set-wanted &lt;selector&gt; &lt;file.json&gt;  set a label's wanted plugins: {"plugins": {"id": "1.2.0"}, "removeOthers": false}
 * plugins delete-wanted &lt;selector&gt;          forget a label's wanted plugins
 * plugins wanted                            list the wanted sets
 * plugins status                            each worker's plugins against its wanted sets
 * options: --url &lt;https://tray&gt; (required), --token-file &lt;file&gt; or TRAY_ADMIN_TOKEN, --json
 * </pre>
 *
 * The admin token is read from a file only its owner can read, or from the environment: never from an option value,
 * which other users of the machine could see.
 */
public final class PluginsCli {

  public static final String COMMAND = "plugins";
  /** CWDI-463: the other client command, {@code store status}. */
  public static final String STORE = "store";
  static final String TOKEN_ENV = "TRAY_ADMIN_TOKEN";
  static final int OK = 0;
  static final int FAILED = 1;
  static final int USAGE = 2;

  static final String HELP = String.join("\n",
      "usage: java -jar tray-server.jar plugins <command> --url <https://tray> [--token-file <file>] [--json]",
      "  upload <id-version.hpk>            upload a plugin package (pdi or both)",
      "  packages                           list the uploaded packages",
      "  set-wanted <selector> <file.json>  set the wanted plugins of * or key=value:",
      "                                     {\"plugins\": {\"cdc-plugin\": \"1.3.0\"}, \"removeOthers\": false}",
      "  delete-wanted <selector>           forget a wanted set",
      "  wanted                             list the wanted sets",
      "  status                             each worker's plugins against its wanted sets",
      "usage: java -jar tray-server.jar store status --url <https://tray> [--token-file <file>] [--json]",
      "  store status                       Tray's database, and whether moving to another one would lose work",
      "The admin token comes from --token-file (readable by you only) or " + TOKEN_ENV + ".");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final PrintStream out;
  private final PrintStream err;
  private final Map<String, String> env;
  private final HttpClient http;

  PluginsCli(PrintStream out, PrintStream err, Map<String, String> env, HttpClient http) {
    this.out = out;
    this.err = err;
    this.env = env;
    this.http = http;
  }

  public static int main(String[] args) {
    return new PluginsCli(System.out, System.err, System.getenv(), HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build()).run(args);
  }

  int run(String[] argv) {
    List<String> words = new ArrayList<>();
    String url = null;
    String tokenFile = null;
    boolean json = false;
    for (int i = 0; i < argv.length; i++) {
      String a = argv[i];
      switch (a) {
        case "--url" -> url = i + 1 < argv.length ? argv[++i] : null;
        case "--token-file" -> tokenFile = i + 1 < argv.length ? argv[++i] : null;
        case "--json" -> json = true;
        case "--help", "-h" -> {
          out.println(HELP);
          return OK;
        }
        default -> {
          if (a.startsWith("--token")) {
            err.println("error: --token would show the token to other users of this machine; use --token-file or "
                + TOKEN_ENV);
            return USAGE;
          }
          if (a.startsWith("--")) {
            err.println("error: unknown option " + a);
            return USAGE;
          }
          words.add(a);
        }
      }
    }
    if (!words.isEmpty() && COMMAND.equals(words.get(0))) {
      words.remove(0);
    } else if (!words.isEmpty() && STORE.equals(words.get(0))) {
      // CWDI-463: "store status" shares the client's options and token handling
      words.set(0, words.size() > 1 && "status".equals(words.get(1)) ? "store-status" : "store");
      if (words.size() > 1 && "store-status".equals(words.get(0))) {
        words.remove(1);
      }
    }
    if (words.isEmpty() || url == null) {
      err.println(HELP);
      return USAGE;
    }
    URI base;
    try {
      base = URI.create(url.replaceAll("/+$", ""));
      boolean local = "localhost".equals(base.getHost()) || "127.0.0.1".equals(base.getHost());
      if (base.getHost() == null || !("https".equals(base.getScheme()) || ("http".equals(base.getScheme()) && local))) {
        err.println("error: --url must be https://host[:port] (http only to this computer)");
        return USAGE;
      }
    } catch (IllegalArgumentException e) {
      err.println("error: --url isn't an address: " + url);
      return USAGE;
    }
    String token;
    try {
      token = token(tokenFile);
    } catch (IOException e) {
      err.println("error: " + e.getMessage());
      return USAGE;
    }
    try {
      return switch (words.get(0)) {
        case "upload" -> upload(base, token, arg(words, 1, "upload needs a package file"), json);
        case "packages" -> show(send(base, token, "GET", "/api/v1/plugins/packages", null), json, "packages");
        case "set-wanted" -> setWanted(base, token, arg(words, 1, "set-wanted needs a selector (* or key=value)"),
            arg(words, 2, "set-wanted needs a JSON file"), json);
        case "delete-wanted" -> show(send(base, token, "DELETE",
            "/api/v1/plugins/wanted/" + path(arg(words, 1, "delete-wanted needs a selector")), null), json, null);
        case "wanted" -> show(send(base, token, "GET", "/api/v1/plugins/wanted", null), json, "wanted");
        case "status" -> show(send(base, token, "GET", "/api/v1/plugins/status", null), json, "workers");
        case "store-status" -> storeStatus(send(base, token, "GET", "/api/v1/store", null), json);
        default -> {
          err.println("error: unknown command " + words.get(0) + "\n" + HELP);
          yield USAGE;
        }
      };
    } catch (IllegalArgumentException e) {
      err.println("error: " + e.getMessage());
      return USAGE;
    } catch (IOException e) {
      err.println("error: " + e.getMessage());
      return FAILED;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return FAILED;
    }
  }

  /**
   * CWDI-463: Tray's database and whether it is safe to move to another one. Prints only what Tray answers, which has
   * no URL, user, password or token; never prints the token it was given.
   */
  private int storeStatus(HttpResponse<String> r, boolean json) {
    if (r.statusCode() >= 400 || json) {
      return show(r, json, null);
    }
    JsonNode n = JSON.readTree(r.body());
    out.println("database:    " + n.path("database").asString("") + " " + n.path("version").asString(""));
    out.println("mode:        " + n.path("mode").asString(""));
    out.println("queued:      " + n.path("queued").asInt());
    out.println("dispatched:  " + n.path("dispatched").asInt());
    out.println("running:     " + n.path("running").asInt());
    boolean safe = n.path("safeToSwitch").asBoolean();
    out.println(safe
        ? "safe to switch: yes. Nothing is waiting or running; stop Tray now to move it to another database."
        : "safe to switch: no. Stop submitting and wait until queued, dispatched and running are all 0.");
    return safe ? OK : FAILED;
  }

  private static String arg(List<String> words, int i, String missing) {
    if (words.size() <= i) {
      throw new IllegalArgumentException(missing);
    }
    return words.get(i);
  }

  /** The token: from the file (only its owner may read it), else the environment. */
  String token(String tokenFile) throws IOException {
    if (tokenFile != null) {
      Path f = Path.of(tokenFile);
      if (!Files.isRegularFile(f)) {
        throw new IOException("no token file " + tokenFile);
      }
      if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
        Set<PosixFilePermission> p = Files.getPosixFilePermissions(f);
        if (p.stream().anyMatch(x -> x.name().startsWith("GROUP") || x.name().startsWith("OTHERS"))) {
          throw new IOException(tokenFile + " can be read by other users: chmod 600 it");
        }
      }
      String t = Files.readString(f, StandardCharsets.UTF_8).strip();
      if (t.isEmpty()) {
        throw new IOException(tokenFile + " is empty");
      }
      return t;
    }
    String t = env.get(TOKEN_ENV);
    if (t == null || t.isBlank()) {
      throw new IOException("give the admin token with --token-file <file> or " + TOKEN_ENV);
    }
    return t.strip();
  }

  private int upload(URI base, String token, String file, boolean json) throws IOException, InterruptedException {
    Path p = Path.of(file);
    if (!Files.isRegularFile(p)) {
      throw new IOException("no such file " + file);
    }
    HttpResponse<String> r = http.send(request(base, token, "/api/v1/plugins/packages?file="
            + URLEncoder.encode(p.getFileName().toString(), StandardCharsets.UTF_8))
        .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofFile(p)).build(),
        HttpResponse.BodyHandlers.ofString());
    return show(r, json, null);
  }

  private int setWanted(URI base, String token, String selector, String file, boolean json)
      throws IOException, InterruptedException {
    String body = Files.readString(Path.of(file), StandardCharsets.UTF_8);
    try {
      JSON.readTree(body);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(file + " isn't JSON: {\"plugins\": {\"id\": \"1.2.0\"}, \"removeOthers\": false}");
    }
    return show(send(base, token, "PUT", "/api/v1/plugins/wanted/" + path(selector), body), json, null);
  }

  private static String path(String selector) {
    return URLEncoder.encode(selector, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private HttpRequest.Builder request(URI base, String token, String path) {
    return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(10))
        .header("Authorization", "Bearer " + token).header("Accept", "application/json");
  }

  private HttpResponse<String> send(URI base, String token, String method, String path, String body)
      throws IOException, InterruptedException {
    HttpRequest.Builder b = request(base, token, path);
    if (body != null) {
      b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
    } else {
      b.method(method, HttpRequest.BodyPublishers.noBody());
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** Prints the answer: as JSON with --json, else a line per item; a refusal as its message (exit 1). */
  private int show(HttpResponse<String> r, boolean json, String list) {
    String body = r.body() == null ? "" : r.body();
    if (r.statusCode() >= 400) {
      String message = body;
      try {
        JsonNode n = JSON.readTree(body);
        message = n.path("error").asString("") + ": " + n.path("message").asString("");
      } catch (RuntimeException notJson) {
        // as sent
      }
      err.println("error: Tray answered " + r.statusCode() + " " + message);
      return FAILED;
    }
    if (json || body.isBlank()) {
      out.println(body.isBlank() ? "{}" : body);
      return OK;
    }
    JsonNode n = JSON.readTree(body);
    if (list == null) {
      out.println(n.toString());
      return OK;
    }
    for (JsonNode x : n.path(list)) {
      switch (list) {
        case "packages" -> out.println(x.path("id").asString("") + " " + x.path("version").asString("") + "  "
            + x.path("sha256").asString("") + "  " + x.path("size").asLong() + " bytes");
        case "wanted" -> out.println(x.path("selector").asString("") + "  " + x.path("plugins").toString()
            + (x.path("removeOthers").asBoolean() ? "  remove-others" : ""));
        default -> out.println(x.path("workerId").asString("") + "  " + x.path("state").asString("")
            + (x.path("message").isString() ? "  " + x.path("message").asString() : "")
            + (x.path("changes").isEmpty() ? "" : "  " + x.path("changes").toString()));
      }
    }
    return OK;
  }
}

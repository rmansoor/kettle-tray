package io.github.rmansoor.tray.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code java -jar tray-server.jar plugins ...} (CWDI-366) against a local stand-in for Tray. */
class PluginsCliTest {
  static final String TOKEN = "admin-token-for-the-cli-test";

  @TempDir Path dir;

  HttpServer tray;
  String url;
  final List<String> seen = new CopyOnWriteArrayList<>();
  int status = 200;
  String answer = "{}";
  final ByteArrayOutputStream out = new ByteArrayOutputStream();
  final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @BeforeEach
  void start() throws Exception {
    tray = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    url = "http://127.0.0.1:" + tray.getAddress().getPort();
    tray.createContext("/", x -> {
      byte[] body = x.getRequestBody().readAllBytes();
      seen.add(x.getRequestMethod() + " " + x.getRequestURI() + " " + x.getRequestHeaders().getFirst("Authorization")
          + " " + x.getRequestHeaders().getFirst("Content-Type") + " " + body.length);
      byte[] a = answer.getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(status, a.length);
      x.getResponseBody().write(a);
      x.close();
    });
    tray.start();
  }

  @AfterEach
  void stop() {
    tray.stop(0);
  }

  int run(Map<String, String> env, String... args) {
    out.reset();
    err.reset();
    return new PluginsCli(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true,
        StandardCharsets.UTF_8), env, HttpClient.newHttpClient()).run(args);
  }

  Path tokenFile(String perms) throws Exception {
    Path f = dir.resolve("tray.token");
    Files.writeString(f, TOKEN + "\n");
    Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(perms));
    return f;
  }

  @Test
  void theTokenComesFromAnOwnerOnlyFileOrTheEnvironmentNeverAFlag() throws Exception {
    assertThat(run(Map.of(), "plugins", "status", "--url", url, "--token", TOKEN)).isEqualTo(PluginsCli.USAGE);
    assertThat(err.toString()).contains("--token-file");
    assertThat(run(Map.of(), "plugins", "status", "--url", url, "--token=" + TOKEN)).isEqualTo(PluginsCli.USAGE);
    assertThat(seen).isEmpty();

    assertThat(run(Map.of(), "plugins", "status", "--url", url, "--token-file", tokenFile("rw-r--r--").toString()))
        .isEqualTo(PluginsCli.USAGE);
    assertThat(err.toString()).contains("can be read by other users");

    answer = "{\"workers\":[{\"workerId\":\"w1\",\"state\":\"differs\",\"changes\":[{\"kind\":\"change\",\"id\":\"cdc-plugin\"}]}]}";
    assertThat(run(Map.of(), "plugins", "status", "--url", url, "--token-file", tokenFile("rw-------").toString()))
        .isEqualTo(PluginsCli.OK);
    assertThat(out.toString()).contains("w1  differs");
    assertThat(seen.get(0)).startsWith("GET /api/v1/plugins/status Bearer " + TOKEN);

    assertThat(run(Map.of(PluginsCli.TOKEN_ENV, TOKEN), "plugins", "wanted", "--url", url)).isEqualTo(PluginsCli.OK);
    assertThat(run(Map.of(), "plugins", "wanted", "--url", url)).isEqualTo(PluginsCli.USAGE);
  }

  @Test
  void uploadSendsTheFileAndARefusalIsItsMessage() throws Exception {
    Path pkg = dir.resolve("cdc-plugin-1.3.0.hpk");
    Files.write(pkg, new byte[] {1, 2, 3, 4});
    answer = "{\"sha256\":\"ab\",\"id\":\"cdc-plugin\"}";
    status = 201;
    assertThat(run(Map.of(PluginsCli.TOKEN_ENV, TOKEN), "plugins", "upload", pkg.toString(), "--url", url))
        .isEqualTo(PluginsCli.OK);
    assertThat(seen.get(0)).isEqualTo("POST /api/v1/plugins/packages?file=cdc-plugin-1.3.0.hpk Bearer " + TOKEN
        + " application/octet-stream 4");

    status = 422;
    answer = "{\"error\":\"package_missing\",\"message\":\"Upload these packages to Tray first: cdc-plugin 1.3.0\"}";
    Path wanted = dir.resolve("wanted.json");
    Files.writeString(wanted, "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}");
    assertThat(run(Map.of(PluginsCli.TOKEN_ENV, TOKEN), "plugins", "set-wanted", "region=eu-west", wanted.toString(),
        "--url", url)).isEqualTo(PluginsCli.FAILED);
    assertThat(err.toString()).contains("422 package_missing: Upload these packages to Tray first");
    assertThat(seen.get(1)).startsWith("PUT /api/v1/plugins/wanted/region%3Deu-west Bearer");
  }

  @Test
  void theAddressMustBeHttpsOrThisComputer() {
    assertThat(run(Map.of(PluginsCli.TOKEN_ENV, TOKEN), "plugins", "status", "--url", "http://tray.example.test"))
        .isEqualTo(PluginsCli.USAGE);
    assertThat(err.toString()).contains("https://");
    assertThat(run(Map.of(), "plugins")).isEqualTo(PluginsCli.USAGE);
  }

  /** CWDI-463: store status says whether Tray may move to another database, and never shows the token. */
  @Test
  void storeStatusSaysWhetherItIsSafeToSwitch() throws Exception {
    answer = "{\"database\":\"H2\",\"version\":\"2.3\",\"mode\":\"evaluation\",\"queued\":0,\"dispatched\":0,"
        + "\"running\":0,\"safeToSwitch\":true}";
    Path f = tokenFile("rw-------");
    assertThat(run(Map.of(), "store", "status", "--url", url, "--token-file", f.toString())).isZero();
    assertThat(seen).last().asString().startsWith("GET /api/v1/store Bearer " + TOKEN);
    String said = out.toString(StandardCharsets.UTF_8);
    assertThat(said).contains("database:    H2 2.3").contains("safe to switch: yes").doesNotContain(TOKEN);

    answer = "{\"database\":\"H2\",\"version\":\"2.3\",\"mode\":\"evaluation\",\"queued\":2,\"dispatched\":0,"
        + "\"running\":1,\"safeToSwitch\":false}";
    assertThat(run(Map.of("TRAY_ADMIN_TOKEN", TOKEN), "store", "status", "--url", url)).isEqualTo(1);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("queued:      2").contains("running:     1")
        .contains("safe to switch: no").doesNotContain(TOKEN);
    assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain(TOKEN);
  }
}

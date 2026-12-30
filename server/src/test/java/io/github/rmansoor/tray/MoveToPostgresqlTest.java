package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * CWDI-463: moving an evaluation install from H2 to PostgreSQL, as the admin guide describes it. Runs where the suite
 * has PostgreSQL (CI's PostgreSQL leg passes it as -Dspring.datasource.url), in a schema of its own.
 *
 * <ol>
 *   <li>Evaluation on an H2 file: a worker registers (its secret is issued) and a job is queued, so the store isn't
 *       safe to switch; once the job is cancelled, it is.</li>
 *   <li>Tray is stopped and started in production mode on an empty PostgreSQL schema.</li>
 *   <li>The same worker registers again with its own secret and is accepted, waits for approval, and is approved.
 *       Nothing of the H2 history came along.</li>
 * </ol>
 */
class MoveToPostgresqlTest {

  private static final String REG = "Qm7vX2pLk9sT4wZr8yN3bH6cJ1dF5gA0eRu";
  private static final String ADMIN = "zP4kW9mQ2xL7vN1rT8sY3bJ6cH0dF5gA-eU";
  private static final String SCHEMA = "tray_move_test";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final HttpClient http = HttpClient.newHttpClient();

  private static ConfigurableApplicationContext start(String... args) {
    List<String> a = new ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1",
        "--tray.reaper.enabled=false", "--tray.dispatch.enabled=false",
        "--tray.registration-token=" + REG, "--tray.admin-token=" + ADMIN));
    a.addAll(List.of(args));
    return new SpringApplicationBuilder(TrayServerApplication.class).run(a.toArray(String[]::new));
  }

  private HttpResponse<String> call(ConfigurableApplicationContext tray, String method, String path, String token,
      String secret, String body) throws Exception {
    int port = ((WebServerApplicationContext) tray).getWebServer().getPort();
    var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (secret != null) {
      b.header("X-Tray-Worker-Secret", secret);
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode json(HttpResponse<String> r, int expected) {
    assertThat(r.statusCode()).as(r.body()).isEqualTo(expected);
    return JSON.readTree(r.body());
  }

  private static final String WORKER = """
      {"workerId":"w-move","name":"move","advertisedUrl":"https://203.0.113.10:8081","pdiVersion":"11.1.0.0",
       "javaVersion":"21.0.5","os":"Linux","cpuCores":4,"maxHeapBytes":4294967296,"slots":2,"labels":{},
       "startedAt":"2026-12-30T10:00:00Z"}""";

  @Test
  void anEvaluationInstallMovesFromH2ToPostgresqlWithItsWorkers(@TempDir Path dir) throws Exception {
    String pgUrl = System.getProperty("spring.datasource.url", "");
    Assumptions.assumeTrue(pgUrl.startsWith("jdbc:postgresql:"), "needs PostgreSQL");
    String user = System.getProperty("spring.datasource.username", "");
    String password = System.getProperty("spring.datasource.password", "");
    try (var c = DriverManager.getConnection(pgUrl, user, password); var s = c.createStatement()) {
      s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    String secret;
    try (var tray = start("--tray.mode=evaluation",
        "--spring.datasource.url=jdbc:h2:file:" + dir.resolve("tray") + ";DB_CLOSE_ON_EXIT=FALSE")) {
      secret = json(call(tray, "POST", "/api/v1/workers", REG, null, WORKER), 200).path("workerSecret").asString();
      assertThat(secret).isNotBlank();
      String job = json(call(tray, "POST", "/api/v1/jobs", ADMIN, null,
          "{\"kind\":\"trans\",\"source\":{\"type\":\"repository\",\"path\":\"/public/move\",\"repository\":\"prod\"}}"),
          201).path("jobId").asString();
      JsonNode busy = json(call(tray, "GET", "/api/v1/store", ADMIN, null, null), 200);
      assertThat(busy.path("database").asString()).isEqualTo("H2");
      assertThat(busy.path("safeToSwitch").asBoolean()).isFalse();
      json(call(tray, "POST", "/api/v1/jobs/" + job + "/cancel", ADMIN, null, null), 200);
      assertThat(json(call(tray, "GET", "/api/v1/store", ADMIN, null, null), 200).path("safeToSwitch").asBoolean())
          .isTrue();
    }

    String sep = pgUrl.contains("?") ? "&" : "?";
    try (var tray = start("--tray.mode=production", "--tray.http.allowed=false",
        "--spring.datasource.url=" + pgUrl + sep + "currentSchema=" + SCHEMA, "--spring.flyway.schemas=" + SCHEMA)) {
      JsonNode store = json(call(tray, "GET", "/api/v1/store", ADMIN, null, null), 200);
      assertThat(store.path("database").asString()).isEqualTo("PostgreSQL");
      assertThat(store.path("mode").asString()).isEqualTo("production");

      JsonNode lease = json(call(tray, "POST", "/api/v1/workers", REG, secret, WORKER), 200);
      assertThat(lease.path("workerState").asString()).as("approval is on in production").isEqualTo("PENDING");
      assertThat(lease.hasNonNull("workerSecret")).as("it keeps the secret it brought").isFalse();
      json(call(tray, "POST", "/api/v1/workers/w-move/approve", ADMIN, null, null), 200);
      assertThat(json(call(tray, "GET", "/api/v1/workers/w-move", ADMIN, null, null), 200).path("state").asString())
          .isEqualTo("ONLINE");
      String beat = ApiTestSupport.heartbeat(1, 0);
      assertThat(call(tray, "PUT", "/api/v1/workers/w-move/heartbeat", REG, "not-its-secret", beat).statusCode())
          .as("another secret is refused").isIn(401, 403);
      assertThat(call(tray, "PUT", "/api/v1/workers/w-move/heartbeat", REG, secret, beat).statusCode())
          .as("its own secret still works").isEqualTo(200);
      assertThat(json(call(tray, "GET", "/api/v1/jobs", ADMIN, null, null), 200).path("jobs")).isEmpty();
    } finally {
      try (var c = DriverManager.getConnection(pgUrl, user, password); var s = c.createStatement()) {
        s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
      }
    }
  }
}

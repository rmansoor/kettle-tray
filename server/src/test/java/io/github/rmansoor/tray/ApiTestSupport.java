package io.github.rmansoor.tray;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Boots Tray on an in-memory database with a movable clock, and empties the registry before each test. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class ApiTestSupport {

  public static final String WORKER_TOKEN = "test-registration-token";
  public static final String ADMIN_TOKEN = "test-admin-token-123456";
  public static final String SUBMIT_TOKEN = "test-submit-token-7890";
  public static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");

  @TestConfiguration
  static class TestClock {
    @Bean
    @Primary
    MutableClock mutableClock() {
      return new MutableClock(T0);
    }
  }

  @Autowired protected MockMvc mvc;
  @Autowired protected MutableClock clock;
  @Autowired protected JdbcClient jdbc;
  @Autowired protected Clock injectedClock;

  @BeforeEach
  void resetRegistry() {
    jdbc.sql("DELETE FROM tray_metric").update();
    jdbc.sql("DELETE FROM tray_run").update();
    jdbc.sql("DELETE FROM tray_pipeline_run").update();
    jdbc.sql("DELETE FROM tray_pipeline_stats").update();
    jdbc.sql("DELETE FROM tray_job_usage").update();
    jdbc.sql("DELETE FROM tray_job").update();
    jdbc.sql("DELETE FROM tray_worker_rest").update();
    jdbc.sql("DELETE FROM tray_worker_event").update();
    jdbc.sql("DELETE FROM tray_worker").update();
    jdbc.sql("DELETE FROM tray_bundled_approval").update();
    secrets.clear();
    clock.set(T0);
  }

  protected static String registration(String id, String name, String url, String labelsJson) {
    return """
        {"workerId":"%s","name":"%s","advertisedUrl":"%s","pdiVersion":"10.1.0.2-301","javaVersion":"21.0.5",
         "os":"Linux 6.6 amd64","cpuCores":8,"maxHeapBytes":8589934592,"slots":4,"labels":%s,
         "startedAt":"2026-12-08T09:59:50Z"}"""
        .formatted(id, name, url, labelsJson);
  }

  protected static String registration(String id) {
    return registration(id, "name-" + id, "https://" + id + ".internal:8081", "{\"region\":\"eu-west\"}");
  }

  protected static String heartbeat(long seq, int slotsInUse) {
    return """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":3221225472,"heapMaxBytes":8589934592,
         "cpuProcessMillis":8812340,"loadAverage":2.41,"threadCount":188,"uptimeMs":2895000,"slotsInUse":%d},
         "runs":[{"carteId":"b2c1","kind":"job","name":"load_dw","status":"Running","startedAt":"2026-12-08T09:58:00Z"}]}"""
        .formatted(seq, slotsInUse);
  }

  /** Worker id -> the secret Tray issued to it, as a real worker keeps it. */
  protected final Map<String, String> secrets = new HashMap<>();
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Registers like a real worker: sends its known secret, and keeps a newly issued one. */
  protected ResultActions register(String body) throws Exception {
    String id;
    try {
      id = JSON.readTree(body).path("workerId").asText();
    } catch (Exception notJson) {
      id = null; // tests that send a broken body
    }
    return registerWithSecret(body, id == null ? null : secrets.get(id));
  }

  protected ResultActions registerWithSecret(String body, String secret) throws Exception {
    var request = post("/api/v1/workers").header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body);
    if (secret != null) {
      request.header(WorkerSecrets.HEADER, secret);
    }
    ResultActions r = mvc.perform(request);
    if (r.andReturn().getResponse().getStatus() == 200) {
      JsonNode lease = JSON.readTree(r.andReturn().getResponse().getContentAsString());
      if (lease.hasNonNull("workerSecret")) {
        secrets.put(lease.get("workerId").asText(), lease.get("workerSecret").asText());
      } else if (secret != null) {
        secrets.put(lease.get("workerId").asText(), secret);
      }
    }
    return r;
  }

  protected ResultActions beat(String id, String body) throws Exception {
    return beatWithSecret(id, body, secrets.get(id));
  }

  protected ResultActions beatWithSecret(String id, String body, String secret) throws Exception {
    var request = put("/api/v1/workers/{id}/heartbeat", id).header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body);
    if (secret != null) {
      request.header(WorkerSecrets.HEADER, secret);
    }
    return mvc.perform(request);
  }

  protected ResultActions deregister(String id) throws Exception {
    return deregisterWithSecret(id, secrets.get(id));
  }

  protected ResultActions deregisterWithSecret(String id, String secret) throws Exception {
    var request = delete("/api/v1/workers/{id}", id).header("Authorization", "Bearer " + WORKER_TOKEN);
    if (secret != null) {
      request.header(WorkerSecrets.HEADER, secret);
    }
    return mvc.perform(request);
  }

  protected ResultActions adminGet(String path, Object... vars) throws Exception {
    return mvc.perform(get(path, vars).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  protected static String body(ResultActions r) throws Exception {
    return r.andReturn().getResponse().getContentAsString();
  }
}

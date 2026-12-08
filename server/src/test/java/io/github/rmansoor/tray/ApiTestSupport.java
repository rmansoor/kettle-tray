package io.github.rmansoor.tray;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Clock;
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
    jdbc.sql("DELETE FROM tray_worker_event").update();
    jdbc.sql("DELETE FROM tray_worker").update();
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

  protected ResultActions register(String body) throws Exception {
    return mvc.perform(post("/api/v1/workers").header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  protected ResultActions beat(String id, String body) throws Exception {
    return mvc.perform(put("/api/v1/workers/{id}/heartbeat", id).header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  protected ResultActions deregister(String id) throws Exception {
    return mvc.perform(delete("/api/v1/workers/{id}", id).header("Authorization", "Bearer " + WORKER_TOKEN));
  }

  protected ResultActions adminGet(String path, Object... vars) throws Exception {
    return mvc.perform(get(path, vars).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  protected static String body(ResultActions r) throws Exception {
    return r.andReturn().getResponse().getContentAsString();
  }
}

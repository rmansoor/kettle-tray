package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.LogFetcher;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** GET /api/v1/jobs/{jobId}/log: a submitter reads the log of its own job, from the worker or the one Tray keeps. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.runs.log-timeout=1s",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.server-runs.servers.pipelines=https://pentaho.internal:8443/pentaho",
    "logging.level.org.springframework.web=TRACE"})
@ExtendWith(OutputCaptureExtension.class)
class JobLogApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String OWNER = "test-pipelines-token-0001";
  private static final String OTHER = "test-scheduler-token-0002";
  private static final String MARKER = "password=hunter2-in-the-log";

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry r) {
    byte[] b = new byte[32];
    new SecureRandom().nextBytes(b);
    String key = Base64.getEncoder().encodeToString(b);
    r.add("tray.runs.logs.key", () -> key);
  }

  @Autowired Dispatcher dispatcher;
  @Autowired LogFetcher fetcher;

  private RunLogStub carte;
  private long seq;
  /** The worker still has the run. */
  private volatile boolean has = true;

  @BeforeEach
  void worker() throws Exception {
    seq = 0;
    has = true;
    carte = new RunLogStub();
    carte.answers = call -> {
      if (call.path().contains("trayRun")) {
        carte.status = 200;
        return "{\"carteId\":\"c1\",\"name\":\"load\"}";
      }
      carte.status = has ? 200 : 404;
      return has ? page(MARKER + "\n", 42) : "{\"error\":\"not_found\",\"message\":\"no such run\"}";
    };
    register(registration("w1", "w1", carte.url(), "{}").replace("10.1.0.2-301", "11.1.0.0-1").replace("\"startedAt\":",
        "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"server-runs-only\"],\"runKeys\":["
            + ServerRunApprovalTest.newKey().json("enc") + "," + ServerRunApprovalTest.newKey().json("sig")
            + "],\"startedAt\":")).andExpect(status().isOk());
    report(null, null);
    String fp = JSON.readTree(body(adminGet("/api/v1/workers/w1"))).at("/serverRuns/fingerprint").asText();
    mvc.perform(put("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"" + fp + "\"}")).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private static String page(String text, int next) {
    try {
      return JSON.writeValueAsString(
          Map.of("text", text, "nextLine", next, "truncated", false, "more", false, "running", false));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void report(String jobId, String state) throws Exception {
    String run = jobId == null ? "" : """
        {"carteId":"c1","kind":"trans","name":"load","status":"%s","startedAt":"2026-12-08T10:00:01Z"%s,"trayJobId":"%s"}"""
        .formatted(state, state.equals("Running") ? "" : ",\"endedAt\":\"2026-12-08T10:00:09Z\"", jobId);
    beat("w1", """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1,"heapMaxBytes":2,"threadCount":1,"uptimeMs":1,
         "slotsInUse":0},"runs":[%s]}""".formatted(++seq, run)).andExpect(status().isOk());
  }

  private String submit() throws Exception {
    return submit("""
        {"kind":"trans","runId":"%s","requestedBy":"suzy","source":{"type":"server","path":"/a.ktr","kettle":"11.1"}}"""
        .formatted(java.util.UUID.randomUUID()));
  }

  private String submit(String job) throws Exception {
    return JSON.readTree(body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + OWNER)
        .contentType(MediaType.APPLICATION_JSON)
        .content(job))
        .andExpect(status().isCreated()))).get("jobId").asText();
  }

  private String running() throws Exception {
    String id = submit();
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    report(id, "Running");
    return id;
  }

  private ResultActions log(String token, String jobId, String query) throws Exception {
    return mvc.perform(get("/api/v1/jobs/" + jobId + "/log" + query).header("Authorization", "Bearer " + token))
        .andExpect(header().string("Cache-Control", containsString("no-store")));
  }

  private void refused(String jobId, int code, String error, boolean again) throws Exception {
    ResultActions r = log(OWNER, jobId, "").andExpect(status().is(code)).andExpect(jsonPath("$.error").value(error));
    assertThat(r.andReturn().getResponse().getHeader("Retry-After")).isEqualTo(again ? "15" : null);
    ContractValidator.assertMatches("Error", body(r));
  }

  @Test
  void theSubmitterReadsTheLogWhileTheWorkerHasTheRun(CapturedOutput out) throws Exception {
    String id = running();
    String answer = body(log(OWNER, id, "").andExpect(status().isOk()));
    ContractValidator.assertMatchesResponse("/jobs/{jobId}/log", "get", 200, answer);
    JsonNode l = JSON.readTree(answer);
    assertThat(l.get("source").asText()).isEqualTo("worker");
    assertThat(l.get("text").asText()).isEqualTo(MARKER + "\n");
    log(OWNER, id, "?source=worker&from=42").andExpect(status().isOk());
    assertThat(JSON.readTree(carte.calls.get(carte.calls.size() - 1).body()).get("fromLine").asInt()).isEqualTo(42);
    log(ADMIN_TOKEN, id, "").andExpect(status().isOk());
    assertThat(out).contains("job log read job=" + id + " source=worker from=42 actor=pipelines")
        .doesNotContain("hunter2");
  }

  @Test
  void someoneElsesJobLooksLikeNone() throws Exception {
    String id = running();
    int calls = carte.calls.size();
    String unknown = "6f1c2d7e-0001-4a1b-8c2d-000000000001";
    String none = body(log(OTHER, unknown, "").andExpect(status().isNotFound()));
    assertThat(body(log(OTHER, id, "").andExpect(status().isNotFound())).replace(id, unknown)).isEqualTo(none);
    log(WORKER_TOKEN, id, "").andExpect(status().isForbidden());
    assertThat(carte.calls).as("the worker isn't asked").hasSize(calls);
  }

  /** Logs are for administrators; a submitter's other jobs stay as closed as they were. */
  @Test
  void aSubmitterReadsNoLogOfItsOtherJobs() throws Exception {
    String id = submit("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/a.ktr\"}}");
    String unknown = "6f1c2d7e-0001-4a1b-8c2d-000000000001";
    assertThat(body(log(OWNER, id, "").andExpect(status().isNotFound())).replace(id, unknown))
        .isEqualTo(body(log(OWNER, unknown, "").andExpect(status().isNotFound())));
    log(ADMIN_TOKEN, id, "").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("log_not_yet"));
  }

  @Test
  void aSubmitterGetsNoLogOverPlainHttp(CapturedOutput out) throws Exception {
    String id = running();
    int calls = carte.calls.size();
    for (String job : new String[] {id, "6f1c2d7e-0001-4a1b-8c2d-000000000001"}) {
      mvc.perform(get("/api/v1/jobs/" + job + "/log").header("Authorization", "Bearer " + OWNER)
          .header("X-Forwarded-Proto", "https").with(r -> {
            r.setRemoteAddr("10.0.0.7");
            return r;
          })).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("link_not_secure"));
    }
    assertThat(carte.calls).hasSize(calls);
    assertThat(out).doesNotContain("job log read job=" + id);
  }

  @Test
  void theKeptLogFollowsWhenTheWorkerNoLongerHasTheRun() throws Exception {
    String id = running();
    report(id, "Finished");
    has = false;
    refused(id, 409, "log_not_yet", true); // wanted, and not fetched yet
    has = true;
    assertThat(fetcher.fetchNext()).isTrue();
    has = false;
    // It was reading the worker's log: the source says that this one starts anew.
    JsonNode l = JSON.readTree(body(log(OWNER, id, "?source=worker&from=42").andExpect(status().isOk())));
    assertThat(l.get("source").asText()).isEqualTo("kept");
    assertThat(l.get("text").asText()).startsWith(MARKER);
    JsonNode end = JSON.readTree(body(log(OWNER, id, "?source=kept&from=" + l.get("next").asInt())
        .andExpect(status().isOk())));
    assertThat(end.get("text").asText()).isEmpty();
    jdbc.sql("DELETE FROM tray_run_log").update();
    refused(id, 404, "log_gone", false);
  }

  @Test
  void aRunThatHasntStartedIsNotYetAndOneThatNeverDidIsGone() throws Exception {
    String id = submit();
    refused(id, 409, "log_not_yet", true);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    refused(id, 409, "log_not_yet", true); // sent, and not reported yet
    String waiting = submit();
    mvc.perform(post("/api/v1/jobs/{id}/cancel", waiting).header("Authorization", "Bearer " + OWNER))
        .andExpect(status().isOk());
    refused(waiting, 404, "log_gone", false);
  }

  @Test
  void aWorkerThatDoesntAnswerIsTheReasonItselfWhileItMayStillHaveTheLog() throws Exception {
    String id = running();
    carte.close();
    refused(id, 409, "worker_unreachable", false);
  }

  @Test
  void aPlaceNeedsItsSource() throws Exception {
    String id = running();
    for (String q : new String[] {"?from=5", "?from=-1", "?source=elsewhere"}) {
      log(OWNER, id, q).andExpect(status().isBadRequest());
    }
  }
}

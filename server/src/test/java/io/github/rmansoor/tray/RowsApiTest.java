package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.CarteSigner;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * POST /api/v1/rows (CWDI-332): who may read a transformation's rows, what they may ask for, and what reaches them.
 * Reading rows must never reach further than submitting the transformation as a job.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.rows.max-rows=1000",
    "tray.rows.max-bytes=100000",
    "tray.rows.max-seconds=60"})
@ExtendWith(OutputCaptureExtension.class)
class RowsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String MARKER = "row-value-hunter2";
  private static final String FIELDS = "{\"fields\":[{\"name\":\"id\",\"type\":\"Integer\",\"length\":9,\"precision\":0},"
      + "{\"name\":\"secret\",\"type\":\"String\",\"length\":-1,\"precision\":-1}]}";
  private static final String SOURCE = "\"source\":{\"type\":\"file\",\"path\":\"/etl/sales.ktr\"}";

  @org.springframework.beans.factory.annotation.Autowired io.github.rmansoor.tray.jobs.ActiveScans scans;
  @org.springframework.beans.factory.annotation.Autowired io.github.rmansoor.tray.jobs.placement.PlacementService placement;

  private RunLogStub carte;

  @BeforeEach
  void workerThatOffersRows() throws Exception {
    carte = new RunLogStub();
    carte.answer = stream(2, "{\"end\":true,\"rows\":2,\"truncated\":false,\"stoppedBy\":null,\"error\":null}");
    registerWorker("[\"signed-dispatch\",\"run-log\",\"rows\"]");
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private void registerWorker(String capabilities) throws Exception {
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":" + capabilities + ",\"startedAt\":")).andExpect(status().isOk());
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk());
  }

  /** The worker's answer: the fields, {@code rows} rows holding the marker, and this end line. */
  private static String stream(int rows, String end) {
    StringBuilder b = new StringBuilder(FIELDS).append('\n');
    for (int i = 1; i <= rows; i++) {
      b.append('[').append(i).append(",\"").append(MARKER).append("\"]\n");
    }
    return b.append(end).append('\n').toString();
  }

  private ResultActions rows(String token, String body) throws Exception {
    var request = post("/api/v1/rows").contentType(MediaType.APPLICATION_JSON).content(body);
    return mvc.perform(token == null ? request : request.header("Authorization", "Bearer " + token));
  }

  private ResultActions job(String token, String body) throws Exception {
    var request = post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(body);
    return mvc.perform(token == null ? request : request.header("Authorization", "Bearer " + token));
  }

  private static List<JsonNode> lines(MvcResult r) throws Exception {
    List<JsonNode> lines = new ArrayList<>();
    for (String line : r.getResponse().getContentAsString(StandardCharsets.UTF_8).split("\n")) {
      if (!line.isEmpty()) {
        lines.add(JSON.readTree(line));
      }
    }
    return lines;
  }

  private static JsonNode last(List<JsonNode> lines) {
    return lines.get(lines.size() - 1);
  }

  @Test
  void relaysTheRowsThroughASignedCall() throws Exception {
    MvcResult r = rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"parameters\":{\"REGION\":\"eu\"}}")
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andReturn();
    assertThat(r.getResponse().getContentType()).startsWith("application/x-ndjson");
    List<JsonNode> lines = lines(r);
    assertThat(lines).hasSize(4);
    assertThat(lines.get(0)).isEqualTo(JSON.readTree(FIELDS));
    assertThat(lines.get(1).toString()).isEqualTo("[1,\"" + MARKER + "\"]");
    ContractValidator.assertMatches("RowsEnd", last(lines).toString());
    assertThat(last(lines).get("rows").asLong()).isEqualTo(2);
    assertThat(last(lines).get("truncated").asBoolean()).isFalse();

    assertThat(carte.calls).hasSize(1);
    RunLogStub.Call call = carte.calls.get(0);
    assertThat(call.path()).isEqualTo("/kettle/trayRows/");
    assertThat(call.authorization()).as("the shared Carte login").isNull();
    JsonNode ask = JSON.readTree(call.body());
    assertThat(ask.get("kind").asText()).isEqualTo("trans");
    assertThat(ask.get("step").asText()).isEqualTo("out");
    assertThat(ask.get("source").get("path").asText()).isEqualTo("/etl/sales.ktr");
    assertThat(ask.get("parameters").get("REGION").asText()).isEqualTo("eu");
    // Left out, the limits are Tray's settings.
    assertThat(ask.get("maxRows").asLong()).isEqualTo(1000);
    assertThat(ask.get("maxBytes").asLong()).isEqualTo(100000);
    assertThat(ask.get("maxSeconds").asInt()).isEqualTo(60);
    // Signed over exactly this body with the worker's secret.
    var m = java.util.regex.Pattern.compile("^v1 t=(\\d+),n=([A-Za-z0-9_-]{16,64}),s=.{43}$").matcher(call.signature());
    assertThat(m.matches()).isTrue();
    String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(secrets.get("w1").getBytes(StandardCharsets.UTF_8)));
    assertThat(call.signature()).isEqualTo(CarteSigner.sign(CarteSigner.key(hash), "POST", "/kettle/trayRows/",
        call.body().getBytes(StandardCharsets.UTF_8), Long.parseLong(m.group(1)), m.group(2)));
  }

  /** Condition 3 of CWDI-332: a token that can't submit a transformation can't read its rows either. */
  @Test
  void aTokenThatCantSubmitCantReadRows() throws Exception {
    String jobBody = "{\"kind\":\"trans\"," + SOURCE + "}";
    String rowsBody = "{" + SOURCE + ",\"step\":\"out\"}";
    for (String token : new String[] {WORKER_TOKEN, "not-a-token-at-all", null}) {
      int jobStatus = job(token, jobBody).andReturn().getResponse().getStatus();
      int rowsStatus = rows(token, rowsBody).andReturn().getResponse().getStatus();
      assertThat(jobStatus).as("submitting with %s", token).isIn(401, 403);
      assertThat(rowsStatus).as("reading rows with %s", token).isEqualTo(jobStatus);
    }
    assertThat(carte.calls).as("the worker was never asked").isEmpty();
    // And every token that may submit may read rows.
    for (String token : new String[] {SUBMIT_TOKEN, ADMIN_TOKEN, "test-pipelines-token-0001"}) {
      job(token, jobBody).andExpect(status().isCreated());
      rows(token, rowsBody).andExpect(status().isOk());
    }
  }

  /** The source, parameter, variable and label checks are the job's own: what can't be submitted can't be read. */
  @Test
  void whatCantBeSubmittedCantBeRead() throws Exception {
    String longValue = "x".repeat(4097);
    StringBuilder many = new StringBuilder("{");
    for (int i = 0; i < 101; i++) {
      many.append(i == 0 ? "" : ",").append("\"P").append(i).append("\":\"v\"");
    }
    many.append('}');
    String[] bad = {
        "\"source\":{\"type\":\"ftp\",\"path\":\"/etl/sales.ktr\"}",
        "\"source\":{\"type\":\"file\",\"path\":\"\"}",
        "\"source\":{\"type\":\"repository\",\"path\":\"/public/sales\"}",
        "\"source\":{\"type\":\"file\",\"path\":\"" + "p".repeat(1025) + "\"}",
        SOURCE + ",\"parameters\":{\"bad name\":\"v\"}",
        SOURCE + ",\"variables\":{\"V\":\"" + longValue + "\"}",
        SOURCE + ",\"parameters\":" + many,
    };
    for (String b : bad) {
      String jobMessage = job(SUBMIT_TOKEN, "{\"kind\":\"trans\"," + b + "}").andExpect(status().isBadRequest())
          .andReturn().getResponse().getContentAsString();
      String rowsMessage = rows(SUBMIT_TOKEN, "{\"step\":\"out\"," + b + "}").andExpect(status().isBadRequest())
          .andReturn().getResponse().getContentAsString();
      assertThat(JSON.readTree(rowsMessage).get("error").asText()).isEqualTo("invalid_request");
      // The same reason, where the job's checks give one (bean validation words its own).
      if (JSON.readTree(jobMessage).get("message").asText().contains("parameters")
          || JSON.readTree(jobMessage).get("message").asText().contains("variables")
          || JSON.readTree(jobMessage).get("message").asText().contains("repository is required")) {
        assertThat(JSON.readTree(rowsMessage).get("message")).isEqualTo(JSON.readTree(jobMessage).get("message"));
      }
    }
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void limitsCanBeLoweredButNotRaised() throws Exception {
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxRows\":1001}").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("maxRows can be at most 1000 here (tray.rows.max-rows)"));
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxBytes\":100001}").andExpect(status().isBadRequest());
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxSeconds\":61}").andExpect(status().isBadRequest());
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxRows\":0}").andExpect(status().isBadRequest());
    assertThat(carte.calls).isEmpty();

    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxRows\":10,\"maxBytes\":500,\"maxSeconds\":5}")
        .andExpect(status().isOk());
    JsonNode ask = JSON.readTree(carte.calls.get(0).body());
    assertThat(ask.get("maxRows").asLong()).isEqualTo(10);
    assertThat(ask.get("maxBytes").asLong()).isEqualTo(500);
    assertThat(ask.get("maxSeconds").asInt()).isEqualTo(5);
  }

  @Test
  void trayHoldsTheLimitEvenIfTheWorkerDoesnt() throws Exception {
    carte.answer = stream(5, "{\"end\":true,\"rows\":5,\"truncated\":false,\"stoppedBy\":null,\"error\":null}");
    List<JsonNode> lines = lines(rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxRows\":2}")
        .andExpect(status().isOk()).andReturn());
    assertThat(lines).hasSize(4);
    assertThat(last(lines).get("rows").asLong()).isEqualTo(2);
    assertThat(last(lines).get("truncated").asBoolean()).isTrue();
    assertThat(last(lines).get("stoppedBy").asText()).isEqualTo("maxRows");

    // Row lines are 24 bytes with their newline: 60 bytes hold two.
    lines = lines(rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\",\"maxBytes\":60}")
        .andExpect(status().isOk()).andReturn());
    assertThat(last(lines).get("rows").asLong()).isEqualTo(2);
    assertThat(last(lines).get("stoppedBy").asText()).isEqualTo("maxBytes");
  }

  @Test
  void anAnswerThatBreaksOffSaysSo() throws Exception {
    carte.answer = stream(1, "").stripTrailing(); // no end line
    JsonNode end = last(lines(rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isOk())
        .andReturn()));
    assertThat(end.get("rows").asLong()).isEqualTo(1);
    assertThat(end.get("truncated").asBoolean()).isTrue();
    assertThat(end.get("error").asText()).isEqualTo("the worker stopped sending before the end");
  }

  @Test
  void nothingTheWorkerWritesIsPassedOnOrLogged(CapturedOutput out) throws Exception {
    carte.answer = stream(2, "{\"end\":true,\"rows\":2,\"truncated\":false,\"stoppedBy\":null,"
        + "\"error\":\"failed near password=" + MARKER + "\"}");
    JsonNode end = last(lines(rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isOk())
        .andReturn()));
    assertThat(end.get("error").asText())
        .isEqualTo("the transformation failed on the worker; its log there says why");

    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\",\"message\":\"no file /secret/" + MARKER + " on this worker\"}";
    String refused = rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").value("not_found"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse().getContentAsString();
    assertThat(refused).doesNotContain(MARKER);

    carte.status = 500;
    carte.answer = "{\"error\":\"start_failed\",\"message\":\"" + MARKER + "\"}";
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("rows_start_failed"));

    // The rows went to the caller and nowhere else; the audit log names who read what.
    String logs = out.getAll();
    assertThat(logs).doesNotContain(MARKER);
    assertThat(logs).contains("submitter reads step 'out' of file /etl/sales.ktr on worker w1");
  }

  @Test
  void onlyWorkersThatOfferRowsAreAsked() throws Exception {
    jdbc.sql("DELETE FROM tray_worker").update();
    secrets.clear();
    registerWorker("[\"signed-dispatch\",\"run-log\"]"); // an older plugin
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("no_worker"));
    assertThat(carte.calls).isEmpty();
  }

  /**
   * A plain read takes a slot on its worker while its rows flow, as a scan does, so placement keeps to the worker's
   * slots between heartbeats; once the slots are full, the next read is a 503 no_worker and the worker isn't asked.
   */
  @Test
  void readsTakeWorkerSlotsUntilTheirRowsEnd() throws Exception {
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    byte[] answer = stream(2, "{\"end\":true,\"rows\":2,\"truncated\":false,\"stoppedBy\":null,\"error\":null}")
        .getBytes(StandardCharsets.UTF_8);
    carte.hold = release;
    carte.holdAfter = FIELDS.length() + 1;
    carte.binary = call -> answer;
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
    try {
      List<java.util.concurrent.Future<MvcResult>> running = new ArrayList<>();
      for (int i = 0; i < 3; i++) { // 4 slots, 1 in use: 3 free
        running.add(pool.submit(() -> rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andReturn()));
      }
      // A read takes its slot before it asks the worker, so wait for both: the slots and the worker's calls.
      long until = System.currentTimeMillis() + 10_000;
      while ((scans.readsNow() < 3 || carte.calls.size() < 3) && System.currentTimeMillis() < until) {
        Thread.sleep(20);
      }
      assertThat(scans.readsNow()).isEqualTo(3);
      assertThat(carte.calls).hasSize(3);
      assertThat(scans.size()).as("reads aren't scans").isZero();
      assertThat(placement.loads().get(0).inFlight()).isEqualTo(3);

      rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.error").value("no_worker"));
      assertThat(carte.calls).as("a worker without a free slot isn't asked").hasSize(3);

      release.countDown();
      for (java.util.concurrent.Future<MvcResult> f : running) {
        List<JsonNode> lines = lines(f.get(20, java.util.concurrent.TimeUnit.SECONDS));
        assertThat(last(lines).get("rows").asLong()).isEqualTo(2);
      }
      assertThat(scans.readsNow()).isZero();
      assertThat(placement.loads().get(0).inFlight()).isZero();
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  /** A read that fails still gives its slot back. */
  @Test
  void aReadThatFailsGivesItsSlotBack() throws Exception {
    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\",\"message\":\"no such step\"}";
    rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isNotFound());
    assertThat(scans.readsNow()).isZero();
    assertThat(placement.loads().get(0).inFlight()).isZero();
  }

  /** A worker whose slots are full of reads, or whose memory is high, says so; the caller may try again shortly. */
  @Test
  void aBusyWorkerIsARetryableNoWorker() throws Exception {
    for (String error : new String[] {"busy", "memory_high"}) {
      carte.status = 503;
      carte.answer = "{\"error\":\"" + error + "\",\"message\":\"worker text\",\"retryAfterSeconds\":30}";
      rows(SUBMIT_TOKEN, "{" + SOURCE + ",\"step\":\"out\"}").andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.error").value("no_worker"))
          .andExpect(header().string("Retry-After", "5"))
          .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(
              org.hamcrest.Matchers.containsString("worker text"))));
      assertThat(scans.readsNow()).isZero();
    }
  }
}

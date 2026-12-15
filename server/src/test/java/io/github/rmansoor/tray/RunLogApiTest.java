package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.api.Dtos.RunLog;
import io.github.rmansoor.tray.jobs.CarteSigner;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** GET /api/v1/runs/{workerId}/{carteId}/log (CWDI-230). The stub is plain http, so this context allows that. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.runs.log-timeout=1s",
    // The shared login is set, so a call that wrongly carried it would show.
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    // Spring writes response bodies to the log at this level.
    "logging.level.org.springframework.web=TRACE",
    "logging.level.org.apache.hc=DEBUG"})
@ExtendWith(OutputCaptureExtension.class)
class RunLogApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String LOG = "/api/v1/runs/{w}/{c}/log";
  private static final String MARKER = "password=hunter2-in-the-log";
  private static final String BOTH = "[\"signed-dispatch\",\"run-log\"]";

  private RunLogStub carte;

  @BeforeEach
  void workerWithARun() throws Exception {
    carte = new RunLogStub();
    carte.answer = page(MARKER + "\n");
    registerWorker(BOTH);
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk()); // reports job b2c1
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private void registerWorker(String capabilities) throws Exception {
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":" + capabilities + ",\"startedAt\":")).andExpect(status().isOk());
  }

  private static String page(String text) throws Exception {
    return JSON.writeValueAsString(
        Map.of("text", text, "nextLine", 42, "truncated", false, "more", true, "running", true));
  }

  /** Every answer, good or bad, must stay out of caches. */
  private ResultActions log() throws Exception {
    return adminGet(LOG, "w1", "b2c1").andExpect(header().string("Cache-Control", containsString("no-store")));
  }

  private void assertConflict(String code) throws Exception {
    ResultActions r = log().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(code));
    ContractValidator.assertMatches("Error", body(r));
    assertThat(body(r)).doesNotContain(MARKER);
  }

  @Test
  void returnsTheLogThroughASignedCallWithoutTheSharedLogin() throws Exception {
    ResultActions r = log().andExpect(status().isOk())
        .andExpect(jsonPath("$.text").value(MARKER + "\n"))
        .andExpect(jsonPath("$.nextLine").value(42));
    ContractValidator.assertMatchesResponse("/runs/{workerId}/{carteId}/log", "get", 200, body(r));
    adminGet(LOG + "?fromLine=42", "w1", "b2c1").andExpect(status().isOk());

    assertThat(carte.calls).hasSize(2);
    RunLogStub.Call call = carte.calls.get(1);
    assertThat(call.method()).isEqualTo("POST");
    assertThat(call.path()).isEqualTo("/kettle/trayLog/");
    assertThat(call.authorization()).as("the shared Carte login").isNull();
    assertThat(JSON.readTree(call.body()))
        .isEqualTo(JSON.readTree("{\"kind\":\"job\",\"carteId\":\"b2c1\",\"fromLine\":42}"));
    // Signed over exactly this body with this worker's secret: recomputing with the same time and nonce must agree.
    var m = java.util.regex.Pattern.compile("^v1 t=(\\d+),n=([A-Za-z0-9_-]{16,64}),s=.{43}$").matcher(call.signature());
    assertThat(m.matches()).isTrue();
    String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(secrets.get("w1").getBytes(StandardCharsets.UTF_8)));
    assertThat(call.signature()).isEqualTo(CarteSigner.sign(CarteSigner.key(hash), "POST", "/kettle/trayLog/",
        call.body().getBytes(StandardCharsets.UTF_8), Long.parseLong(m.group(1)), m.group(2)));
  }

  @Test
  void onlyTheAdminMayReadALog() throws Exception {
    for (String token : List.of(SUBMIT_TOKEN, WORKER_TOKEN, "test-pipelines-token-0001")) {
      mvc.perform(get(LOG, "w1", "b2c1").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
    }
    mvc.perform(get(LOG, "w1", "b2c1")).andExpect(status().isUnauthorized());
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void theTextIsNeverLoggedOrStored(CapturedOutput out) throws Exception {
    log().andExpect(status().isOk());
    carte.answer = "{\"text\":\"" + MARKER; // broken JSON: the parser's message must not quote it either
    assertConflict("run_log_unavailable");

    assertThat(out).contains("run log read worker=w1 run=b2c1 fromLine=0 actor=admin").doesNotContain("hunter2");
    assertThat(new RunLog(MARKER, 1, false, false, false).toString()).doesNotContain("hunter2");
    for (String table : List.of("tray_worker", "tray_worker_event", "tray_run", "tray_job", "tray_metric")) {
      assertThat(jdbc.sql("SELECT * FROM " + table).query().listOfRows().toString()).doesNotContain("hunter2");
    }
  }

  @Test
  void aRunTrayOrCarteDoesntKnowIs404() throws Exception {
    adminGet(LOG, "w1", "nope").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("unknown_run"));
    adminGet(LOG, "w2", "b2c1").andExpect(status().isNotFound());
    assertThat(carte.calls).isEmpty();

    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\",\"message\":\"no such job on this worker\"}";
    log().andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("run_gone"));
    carte.answer = "<html>Not found</html>"; // Carte itself: no trayLog there
    assertConflict("run_log_unavailable");
  }

  @Test
  void aWorkerThatDoesntAdvertiseRunLogIsNotCalled() throws Exception {
    for (String capabilities : List.of("[\"signed-dispatch\"]", "[\"run-log\"]", "[]")) {
      registerWorker(capabilities);
      assertConflict("run_log_unsupported");
    }
    assertThat(carte.calls).isEmpty();
    registerWorker(BOTH);
    log().andExpect(status().isOk());
  }

  @Test
  void anUnapprovedOrDeregisteredWorkerIsNotCalled() throws Exception {
    jdbc.sql("UPDATE tray_worker SET approved = FALSE").update();
    assertConflict("invalid_state");
    jdbc.sql("UPDATE tray_worker SET approved = TRUE").update();
    deregister("w1").andExpect(status().is2xxSuccessful());
    assertConflict("invalid_state");
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void aCarteLoginPromptMeansTheLogIsUnavailable() throws Exception {
    carte.status = 401;
    carte.answer = "<html>Unauthorized</html>";
    log().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("run_log_unavailable"))
        .andExpect(jsonPath("$.message").value(containsString("Carte engine is older")));
    assertThat(carte.calls).as("not tried again with a login").hasSize(1);
    carte.answer = "{\"error\":\"unauthorized\",\"message\":\"the signature doesn't match\"}";
    log().andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("signature")));
  }

  @Test
  void otherRefusalsAndRedirectsAreConflictsToo() throws Exception {
    carte.status = 403;
    carte.answer = "{\"error\":\"http_refused\",\"message\":\"x\"}";
    assertConflict("run_log_http_refused");
    carte.status = 500;
    carte.answer = MARKER;
    assertConflict("run_log_unavailable");
    carte.status = 302;
    carte.location = "/elsewhere";
    carte.answer = "";
    int before = carte.calls.size();
    assertConflict("run_log_unavailable");
    assertThat(carte.calls).as("the redirect wasn't followed").hasSize(before + 1);
  }

  @Test
  void anAnswerThatIsTooLargeOrNotALogIsRefused() throws Exception {
    // 256 KiB of a character JSON writes as six bytes is the largest honest answer.
    carte.answer = page("\u0001".repeat(256 * 1024));
    assertThat(carte.answer.length()).isGreaterThan(6 * 256 * 1024);
    log().andExpect(status().isOk());
    carte.answer = page("x".repeat(256 * 1024 + 1));
    assertConflict("run_log_unavailable");
    carte.answer = page("ok") + " ".repeat(2 * 1024 * 1024);
    assertConflict("run_log_unavailable");
    for (String bad : List.of("[]", "{}", page("ok").replace("42", "-1"), page("ok").replace("42", "\"42\""),
        page("ok").replace("\"ok\"", "null"))) {
      carte.answer = bad;
      assertConflict("run_log_unavailable");
    }
  }

  @Test
  void aWorkerThatDripsItsAnswerIsCutOff() throws Exception {
    carte.drip = true;
    Instant start = Instant.now();
    assertConflict("worker_unreachable");
    assertThat(Duration.between(start, Instant.now())).isBetween(Duration.ofMillis(900), Duration.ofSeconds(5));
  }

  @Test
  void aWorkerThatIsDownIsAConflict() throws Exception {
    carte.close();
    assertConflict("worker_unreachable");
  }

  @Test
  void aBadFromLineIs400() throws Exception {
    for (String bad : List.of("-1", "x", "99999999999")) {
      adminGet(LOG + "?fromLine=" + bad, "w1", "b2c1").andExpect(status().isBadRequest());
    }
    assertThat(carte.calls).isEmpty();
  }
}

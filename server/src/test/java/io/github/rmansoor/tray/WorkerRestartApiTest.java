package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.registry.Reaper;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** POST /api/v1/workers/{id}/restart and GET /api/v1/workers/{id}/reachable (CWDI-459). */
@TestPropertySource(properties = {"tray.dev-mode=true", "tray.runs.log-timeout=1s"})
@ExtendWith(OutputCaptureExtension.class)
class WorkerRestartApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired Reaper reaper;

  private RunLogStub carte;

  @BeforeEach
  void worker() throws Exception {
    carte = new RunLogStub();
    carte.status = 202;
    carte.answer = "{\"stopping\":2}";
    registerWorker("[\"signed-dispatch\",\"worker-restart\"]", "2026-12-08T09:59:50Z", null);
  }

  @AfterEach
  void close() {
    carte.close();
  }

  private void registerWorker(String capabilities, String startedAt, String restart) throws Exception {
    String body = registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":\"2026-12-08T09:59:50Z\"", "\"capabilities\":" + capabilities + ",\"startedAt\":\""
            + startedAt + "\"" + (restart == null ? "" : ",\"restart\":" + restart));
    register(body).andExpect(status().isOk());
  }

  private ResultActions restart(String token) throws Exception {
    return mvc.perform(post("/api/v1/workers/{id}/restart", "w1").header("Authorization", "Bearer " + token));
  }

  private ResultActions restart() throws Exception {
    return restart(ADMIN_TOKEN);
  }

  private ResultActions reachable() throws Exception {
    return adminGet("/api/v1/workers/{id}/reachable", "w1");
  }

  @Test
  void anAdminRestartsAWorkerWithASignedCall(CapturedOutput out) throws Exception {
    ResultActions r = restart().andExpect(status().isAccepted())
        .andExpect(jsonPath("$.workerId").value("w1")).andExpect(jsonPath("$.stopping").value(2));
    ContractValidator.assertMatchesResponse("/workers/{id}/restart", "post", 202, body(r));
    RunLogStub.Call call = carte.calls.get(carte.calls.size() - 1);
    assertThat(call.path()).isEqualTo("/kettle/trayRestart/");
    assertThat(call.signature()).startsWith("v1 t=");
    assertThat(call.authorization()).as("the shared Carte login").isNull();
    JsonNode sent = JSON.readTree(call.body());
    assertThat(sent.path("action").asText()).isEqualTo("restart");
    assertThat(sent.path("requestedBy").asText()).isNotBlank();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.restart.restarting").value(true));
    assertThat(out.getOut()).contains("worker=w1 restart asked by").contains("2 run(s) will stop");
  }

  @Test
  void onlyAnAdminMayRestart() throws Exception {
    restart(SUBMIT_TOKEN).andExpect(status().isForbidden());
    restart(WORKER_TOKEN).andExpect(status().isForbidden());
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void oneRestartAtATime() throws Exception {
    restart().andExpect(status().isAccepted());
    restart().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("already_restarting"));
    assertThat(carte.calls).hasSize(1);
  }

  @Test
  void theWorkersOwnAlreadyRestartingIsPassedOn() throws Exception {
    carte.status = 409;
    carte.answer = "{\"error\":\"already_restarting\",\"message\":\"this worker is already restarting\"}";
    restart().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("already_restarting"));
  }

  @Test
  void theRestartEndsWhenTheWorkerRegistersAgainAndItsNoteShows(CapturedOutput out) throws Exception {
    restart().andExpect(status().isAccepted());
    clock.advance(Duration.ofSeconds(20));
    registerWorker("[\"signed-dispatch\",\"worker-restart\"]", "2026-12-08T10:00:20Z",
        "{\"requestedBy\":\"admin\",\"at\":\"2026-12-08T10:00:20Z\",\"runsNotStopped\":1,"
            + "\"message\":\"1 run didn't stop; restart the worker's process\"}");
    ResultActions w = adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.restart.restarting").value(false))
        .andExpect(jsonPath("$.restart.note").value("1 run didn't stop; restart the worker's process"));
    assertMatchesResponse("/workers/{id}", "get", 200, body(w));
    assertThat(out.getOut()).contains("worker=w1 restart asked by").contains("done: re-registered at")
        .contains("1 run didn't stop");
    // A real process restart registers without the note: it no longer shows.
    registerWorker("[\"signed-dispatch\",\"worker-restart\"]", "2026-12-08T10:05:00Z", null);
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.restart").doesNotExist());
  }

  @Test
  void aRestartWithoutARegistrationWithinThreeMinutesFails(CapturedOutput out) throws Exception {
    restart().andExpect(status().isAccepted());
    clock.advance(Duration.ofSeconds(181));
    reaper.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.restart").doesNotExist());
    assertThat(out.getOut()).contains("failed: it didn't register again within 3 min");
    restart().andExpect(status().isAccepted());
  }

  @Test
  void aWorkerWhosePluginIsTooOldCantBeRestarted() throws Exception {
    registerWorker("[\"signed-dispatch\"]", "2026-12-08T09:59:50Z", null);
    restart().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("worker_restart_unsupported"));
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void anOfflineWorkerThatStillAnswersCanBeRestarted() throws Exception {
    clock.advance(Duration.ofSeconds(200));
    reaper.run();
    reaper.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("OFFLINE"));
    carte.status = 200;
    carte.answer = "{\"ok\":true,\"restarting\":false}";
    ResultActions r = reachable().andExpect(status().isOk()).andExpect(jsonPath("$.reachable").value(true));
    assertMatchesResponse("/workers/{id}/reachable", "get", 200, body(r));
    assertThat(JSON.readTree(carte.calls.get(0).body()).path("action").asText()).isEqualTo("ping");
    carte.status = 202;
    carte.answer = "{\"stopping\":0}";
    restart().andExpect(status().isAccepted());
  }

  @Test
  void aWorkerThatDoesntAnswerIsSaidToBeUnreachable() throws Exception {
    carte.close();
    reachable().andExpect(status().isOk()).andExpect(jsonPath("$.reachable").value(false));
    restart().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("worker_unreachable"));
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.restart").doesNotExist());
  }
}

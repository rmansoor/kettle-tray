package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** POST /api/v1/runs/{workerId}/{carteId}/stop, pause and resume (CWDI-247). */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-timeout=1s",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass"})
@ExtendWith(OutputCaptureExtension.class)
class RunControlApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  private RunLogStub carte;

  @BeforeEach
  void workerWithARun() throws Exception {
    carte = new RunLogStub();
    carte.answer = answer(true, "stopping");
    registerWorker("[\"signed-dispatch\",\"run-control\"]");
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk()); // reports job b2c1
  }

  @AfterEach
  void close() {
    carte.close();
  }

  private static String answer(boolean applied, String state) {
    return "{\"applied\":" + applied + ",\"state\":\"" + state + "\",\"more\":\"canary\"}";
  }

  private void registerWorker(String capabilities) throws Exception {
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":" + capabilities + ",\"startedAt\":")).andExpect(status().isOk());
  }

  private ResultActions control(String token, String action) throws Exception {
    return mvc.perform(post("/api/v1/runs/{w}/{c}/{a}", "w1", "b2c1", action)
        .header("Authorization", "Bearer " + token));
  }

  private ResultActions control(String action) throws Exception {
    return control(ADMIN_TOKEN, action).andExpect(header().string("Cache-Control", containsString("no-store")));
  }

  /** A job Tray sent to this worker as the given run. */
  private String job(String carteId) throws Exception {
    String created = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/etl/load_dw.kjb\"}}"))
        .andExpect(status().isCreated()));
    String id = JSON.readTree(created).get("jobId").asText();
    Timestamp now = Timestamp.from(clock.instant());
    jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1', carte_id = ?, dispatched_at = ?, started_at = ?, "
        + "attempts = 1 WHERE job_id = ?").params(carteId, now, now, id).update();
    jdbc.sql("UPDATE tray_run SET tray_job_id = ? WHERE worker_id = 'w1' AND carte_id = 'b2c1'").param(id).update();
    return id;
  }

  private String stateOf(String jobId) {
    return jdbc.sql("SELECT state FROM tray_job WHERE job_id = ?").param(jobId).query(String.class).single();
  }

  @Test
  void asksTheWorkerWithASignedCallAndPassesItsAnswerOn() throws Exception {
    // Over http, without tray.runs.log-allow-http: like trayStop, this carries nothing worth reading.
    for (String[] c : new String[][] {{"stop", "stopping"}, {"pause", "paused"}, {"resume", "running"}}) {
      carte.answer = answer(true, c[1]);
      ResultActions r = control(c[0]).andExpect(status().isOk());
      ContractValidator.assertMatchesResponse("/runs/{workerId}/{carteId}/" + c[0], "post", 200, body(r));
      assertThat(JSON.readTree(body(r))).isEqualTo(JSON.readTree(
          "{\"applied\":true,\"state\":\"" + c[1] + "\",\"jobCancelled\":false}"));
      RunLogStub.Call call = carte.calls.get(carte.calls.size() - 1);
      assertThat(call.path()).isEqualTo("/kettle/trayControl/");
      assertThat(call.signature()).startsWith("v1 t=");
      assertThat(call.authorization()).as("the shared Carte login").isNull();
      assertThat(JSON.readTree(call.body())).isEqualTo(JSON.readTree(
          "{\"kind\":\"job\",\"carteId\":\"b2c1\",\"action\":\"" + c[0] + "\"}"));
    }
  }

  @Test
  void aRunThatHasJustEndedIsNotCalledStopped() throws Exception {
    String id = job("b2c1");
    carte.answer = answer(false, "finished");
    control("stop").andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false))
        .andExpect(jsonPath("$.state").value("finished")).andExpect(jsonPath("$.jobCancelled").value(false));
    assertThat(stateOf(id)).as("left for the worker's own report").isEqualTo("RUNNING");
  }

  @Test
  void stoppingTheRunOfATrayJobCancelsTheJob() throws Exception {
    String id = job("b2c1");
    carte.answer = answer(true, "paused");
    control("pause").andExpect(jsonPath("$.jobCancelled").value(false));
    assertThat(stateOf(id)).isEqualTo("RUNNING");
    carte.answer = answer(true, "stopping");
    control("stop").andExpect(status().isOk()).andExpect(jsonPath("$.jobCancelled").value(true));
    assertThat(stateOf(id)).isEqualTo("CANCELLED");
  }

  @Test
  void anEarlierAttemptsRunDoesNotCancelTheJob() throws Exception {
    String id = job("another-run");
    control("stop").andExpect(status().isOk()).andExpect(jsonPath("$.jobCancelled").value(false));
    assertThat(stateOf(id)).isEqualTo("RUNNING");
  }

  @Test
  void noAnswerIsNeitherAStopNorAFailure() throws Exception {
    String id = job("b2c1");
    carte.drip = true;
    ResultActions r = control("stop").andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("run_control_unknown"));
    ContractValidator.assertMatches("Error", body(r));
    assertThat(stateOf(id)).isEqualTo("RUNNING");
  }

  @Test
  void aWorkerThatCannotBeReachedHasNotBeenAsked() throws Exception {
    String id = job("b2c1");
    carte.close();
    control("stop").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("worker_unreachable"));
    assertThat(stateOf(id)).isEqualTo("RUNNING");
  }

  @Test
  void aWorkerWithoutTheCapabilityIsNotCalled() throws Exception {
    registerWorker("[\"signed-dispatch\",\"run-log\",\"run-details\"]");
    for (String action : List.of("stop", "pause", "resume")) {
      control(action).andExpect(status().isConflict())
          .andExpect(jsonPath("$.error").value("run_control_unsupported"));
    }
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void anUnusableAnswerIsNotTakenForAStop() throws Exception {
    String id = job("b2c1");
    for (String bad : List.of("{}", "[]", "nonsense", "{\"applied\":true}", "{\"applied\":\"yes\",\"state\":\"stopped\"}",
        answer(true, "canary"))) {
      carte.answer = bad;
      ResultActions r = control("stop").andExpect(status().isConflict())
          .andExpect(jsonPath("$.error").value("run_control_unavailable"));
      assertThat(body(r)).doesNotContain("canary");
    }
    assertThat(stateOf(id)).isEqualTo("RUNNING");
  }

  @Test
  void aRunTheWorkerForgotIs404() throws Exception {
    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\"}";
    control("stop").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("run_gone"));
  }

  @Test
  void onlyTheAdminMayAndOnlyTheseThree() throws Exception {
    for (String token : List.of(SUBMIT_TOKEN, WORKER_TOKEN)) {
      control(token, "stop").andExpect(status().isForbidden());
    }
    mvc.perform(post("/api/v1/runs/w1/b2c1/stop")).andExpect(status().isUnauthorized());
    control(ADMIN_TOKEN, "kill").andExpect(status().isNotFound());
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void everyAttemptIsAudited(CapturedOutput out) throws Exception {
    control("pause");
    control("pause");
    carte.status = 401;
    control("stop");
    String line = " worker=w1 run=b2c1 actor=";
    assertThat(out.toString().split("run pause" + line, -1)).hasSize(3);
    assertThat(out.toString()).containsPattern("run stop" + line + "\\S+: run_control_unavailable");
  }
}

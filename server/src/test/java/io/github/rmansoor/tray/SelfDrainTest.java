package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.registry.Reaper;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-181: a worker that is shutting down drains itself, and only itself. */
@ExtendWith(OutputCaptureExtension.class)
class SelfDrainTest extends ApiTestSupport {

  @Autowired Reaper reaper;
  @Autowired Dispatcher dispatcher;

  @BeforeEach
  void aWorker() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
  }

  private ResultActions drainSelf(String id, String secret) throws Exception {
    var request = post("/api/v1/workers/{id}/drain", id).header("Authorization", "Bearer " + WORKER_TOKEN);
    return mvc.perform(secret == null ? request : request.header(WorkerSecrets.HEADER, secret));
  }

  private ResultActions admin(String action, String id) throws Exception {
    return mvc.perform(post("/api/v1/workers/{id}/" + action, id).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  private void assertState(String state) throws Exception {
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value(state));
  }

  @Test
  void aWorkerDrainsItselfAndGetsNoNewJobs(CapturedOutput log) throws Exception {
    ResultActions r = drainSelf("w1", secrets.get("w1")).andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("DRAINING"));
    ContractValidator.assertMatches("Worker", body(r));
    // It still beats, and what an admin wants hasn't changed.
    beat("w1", heartbeat(1, 1)).andExpect(jsonPath("$.workerState").value("DRAINING"))
        .andExpect(jsonPath("$.desiredState").value("ONLINE"));
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.events[0].reason").value("shutting down: drained itself"))
        .andExpect(jsonPath("$.events[0].actor").value("worker"));
    assertThat(log).contains("drain worker=w1 actor=worker");

    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/etl/a.kjb\"}}")).andExpect(status().isCreated());
    assertThat(dispatcher.dispatchOnce()).isZero();
    adminGet("/api/v1/jobs").andExpect(jsonPath("$.jobs[0].state").value("QUEUED"));

    drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
    assertThat(body(adminGet("/api/v1/workers/{id}", "w1")).split("drained itself", -1)).as("one event").hasSize(2);
  }

  @Test
  void itNeedsTheWorkersOwnSecret() throws Exception {
    register(registration("w2")).andExpect(status().isOk());
    drainSelf("w1", null).andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("worker_secret_required"));
    drainSelf("w1", secrets.get("w2")).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("worker_secret_mismatch"));
    drainSelf("nobody", secrets.get("w1")).andExpect(status().isNotFound());
    mvc.perform(post("/api/v1/workers/w1/drain").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .header(WorkerSecrets.HEADER, secrets.get("w1"))).andExpect(status().isForbidden());
    assertState("ONLINE");
  }

  @Test
  void aWorkerCantResumeOrApproveItself() throws Exception {
    admin("drain", "w1").andExpect(status().isOk());
    for (String action : new String[] {"resume", "approve"}) {
      mvc.perform(post("/api/v1/workers/w1/" + action).header("Authorization", "Bearer " + WORKER_TOKEN)
          .header(WorkerSecrets.HEADER, secrets.get("w1"))).andExpect(status().isForbidden());
    }
    assertState("DRAINING");
  }

  @Test
  void registeringAgainEndsItButNotAnAdminsDrain() throws Exception {
    drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    register(registration("w1")).andExpect(jsonPath("$.workerState").value("ONLINE"));

    for (boolean adminFirst : new boolean[] {true, false}) {
      if (adminFirst) {
        admin("drain", "w1").andExpect(status().isOk());
        drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
      } else {
        drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
        admin("drain", "w1").andExpect(status().isOk());
      }
      deregister("w1").andExpect(status().isNoContent());
      register(registration("w1")).andExpect(jsonPath("$.workerState").value("DRAINING"));
      admin("resume", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ONLINE"));
    }
  }

  @Test
  void theWorkerSaysItIsShuttingDownUntilItRegistersAgainOrIsGone() throws Exception {
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.shuttingDown").doesNotExist());
    admin("drain", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.shuttingDown").doesNotExist());

    drainSelf("w1", secrets.get("w1")).andExpect(jsonPath("$.shuttingDown").value(true));
    ResultActions r = adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.shuttingDown").value(true));
    ContractValidator.assertMatches("WorkerDetail", body(r));
    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers[0].shuttingDown").value(true));
    clock.advance(Duration.ofSeconds(45));
    reaper.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("STALE"))
        .andExpect(jsonPath("$.shuttingDown").value(true));

    deregister("w1").andExpect(status().isNoContent());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.shuttingDown").doesNotExist());
    register(registration("w1")).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.shuttingDown").doesNotExist());
  }

  @Test
  void missedHeartbeatsDontUndoIt() throws Exception {
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk());
    drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(45));
    reaper.run();
    assertState("STALE");
    beat("w1", heartbeat(2, 1)).andExpect(jsonPath("$.workerState").value("DRAINING"));
  }

  @Test
  void anAdminCantResumeAWorkerThatIsShuttingDownButCanLiftTheirOwnDrain() throws Exception {
    drainSelf("w1", secrets.get("w1")).andExpect(status().isOk());
    admin("resume", "w1").andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value(containsString("is shutting down")));
    admin("drain", "w1").andExpect(status().isOk());
    admin("resume", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAINING"));
    register(registration("w1")).andExpect(jsonPath("$.workerState").value("ONLINE"));
  }

  @Test
  void anUnapprovedWorkerStaysPendingAndIsntPutToWorkByAnApproval() throws Exception {
    jdbc.sql("UPDATE tray_worker SET approved = FALSE, state = 'PENDING'").update();
    drainSelf("w1", secrets.get("w1")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING"));
    beat("w1", heartbeat(1, 0)).andExpect(jsonPath("$.workerState").value("PENDING"));
    admin("approve", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAINING"));
  }

  @Test
  void aWorkerThatIsGoneIsToldToRegister() throws Exception {
    String secret = secrets.get("w1");
    deregister("w1").andExpect(status().isNoContent());
    drainSelf("w1", secret).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("unknown_worker"));
  }
}

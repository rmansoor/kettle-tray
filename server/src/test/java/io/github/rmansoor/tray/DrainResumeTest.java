package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.registry.Reaper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-177: admins drain a worker (no new jobs; it finishes what it runs) and resume it. */
class DrainResumeTest extends ApiTestSupport {

  @Autowired Reaper reaper;

  private ResultActions admin(String action, String id) throws Exception {
    return mvc.perform(post("/api/v1/workers/{id}/" + action, id).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  @Test
  void drainingAnOnlineWorkerTakesEffectAtOnceAndIsToldInItsHeartbeat() throws Exception {
    register(registration("w1")).andExpect(status().isOk());

    ResultActions r = admin("drain", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAINING"));
    assertMatches("Worker", body(r));
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk())
        .andExpect(jsonPath("$.workerState").value("DRAINING"))
        .andExpect(jsonPath("$.desiredState").value("DRAINING"));
    adminGet("/api/v1/environment").andExpect(jsonPath("$.workers.DRAINING").value(1));

    admin("resume", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ONLINE"));
    beat("w1", heartbeat(2, 0)).andExpect(jsonPath("$.desiredState").value("ONLINE"));
    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.events[*].reason", contains("resumed by admin", "drained by admin", "registered")))
        .andExpect(jsonPath("$.events[0].actor").value("admin"));
  }

  @Test
  void repeatingADrainChangesNothing() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    admin("drain", "w1").andExpect(status().isOk());
    admin("drain", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAINING"));
    admin("resume", "w1").andExpect(status().isOk());
    admin("resume", "w1").andExpect(status().isOk());
    String events = body(adminGet("/api/v1/workers/{id}", "w1"));
    assertThat(events.split("drained by admin", -1)).hasSize(2);
    assertThat(events.split("resumed by admin", -1)).hasSize(2);
  }

  @Test
  void aStaleWorkerThatIsDrainedComesBackDraining() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(45));
    reaper.run();
    admin("drain", "w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("STALE"));
    beat("w1", heartbeat(1, 0)).andExpect(jsonPath("$.workerState").value("DRAINING"));
  }

  @Test
  void aDrainedWorkerStaysDrainedWhenItRegistersAgain() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    admin("drain", "w1").andExpect(status().isOk());
    register(registration("w1")).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("DRAINING"));
  }

  @Test
  void onlyLiveApprovedWorkersCanBeDrainedAndOnlyByAdmins() throws Exception {
    admin("drain", "nobody").andExpect(status().isNotFound());
    register(registration("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    admin("drain", "w1").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("invalid_state"));
    admin("resume", "w1").andExpect(status().isConflict());

    register(registration("w2")).andExpect(status().isOk());
    mvc.perform(post("/api/v1/workers/w2/drain").header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
  }
}

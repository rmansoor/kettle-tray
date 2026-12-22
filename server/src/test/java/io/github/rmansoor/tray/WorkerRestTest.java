package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.registry.WorkerRest;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-335: a worker that keeps failing rests for a while; an admin can clear it. */
class WorkerRestTest extends ApiTestSupport {

  @Autowired WorkerRest rest;

  @BeforeEach
  void oneWorker() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beat("w1", heartbeat(1, 0)).andExpect(status().isOk());
  }

  private ResultActions clear(String id, String token) throws Exception {
    return mvc.perform(post("/api/v1/workers/{id}/clear-rest", id).header("Authorization", "Bearer " + token));
  }

  /** Three failures of different incidents, 31 s apart. */
  private void failThreeTimes() {
    for (int i = 0; i < 3; i++) {
      rest.failed("w1", "worker_gone", "went OFFLINE while it held job " + i);
      clock.advance(Duration.ofSeconds(31));
    }
  }

  @Test
  void threeFailuresInARowRestTheWorkerAndTheApiSaysUntilWhen() throws Exception {
    rest.failed("w1", "worker_gone", "a");
    clock.advance(Duration.ofSeconds(31));
    rest.failed("w1", "not_reported", "b");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting").doesNotExist());
    clock.advance(Duration.ofSeconds(31));
    rest.failed("w1", "dispatch", "the worker can't be reached: ConnectException");

    String body = body(adminGet("/api/v1/workers/{id}", "w1").andExpect(status().isOk())
        .andExpect(jsonPath("$.resting.until").value("2026-12-08T10:06:02Z"))
        .andExpect(jsonPath("$.resting.failures").value(3))
        .andExpect(jsonPath("$.resting.lastFailure").value("dispatch: the worker can't be reached: ConnectException"))
        .andExpect(jsonPath("$.events[0].reason").value("resting until 2026-12-08T10:06:02Z after 3 failed runs in a row")));
    assertMatches("WorkerDetail", body);

    clock.advance(Duration.ofMinutes(5).plusSeconds(1));
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting").doesNotExist());
  }

  @Test
  void runsLostTogetherInOneIncidentCountOnce() throws Exception {
    rest.failed("w1", "worker_restarted", "job 1");
    rest.failed("w1", "worker_restarted", "job 2");
    clock.advance(Duration.ofSeconds(10));
    rest.failed("w1", "worker_restarted", "job 3");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting").doesNotExist());
    assertThat(streak()).isEqualTo(1);
  }

  @Test
  void eachRestInARowIsTwiceAsLongUpToAnHour() throws Exception {
    long[] minutes = {5, 10, 20, 40, 60, 60};
    for (long m : minutes) {
      failThreeTimes();
      clock.advance(Duration.ofSeconds(-31)); // the rest began at the third failure
      String until = clock.instant().plus(Duration.ofMinutes(m)).toString();
      adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting.until").value(until));
      clock.advance(Duration.ofMinutes(m).plusSeconds(1));
    }
  }

  @Test
  void aRunThatEndsWellStartsTheCountAndTheDoublingOver() throws Exception {
    failThreeTimes();
    rest.succeeded("w1");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting").doesNotExist());
    failThreeTimes();
    clock.advance(Duration.ofSeconds(-31));
    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.resting.until").value(clock.instant().plus(Duration.ofMinutes(5)).toString()));
  }

  @Test
  void anAdminClearsTheRestAndOnlyAnAdminCan() throws Exception {
    failThreeTimes();
    clear("w1", WORKER_TOKEN).andExpect(status().isForbidden());
    clear("w1", SUBMIT_TOKEN).andExpect(status().isForbidden());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.resting.failures").value(3));

    String body = body(clear("w1", ADMIN_TOKEN).andExpect(status().isOk())
        .andExpect(jsonPath("$.workerId").value("w1"))
        .andExpect(jsonPath("$.resting").doesNotExist()));
    assertMatches("Worker", body);
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.events[0].reason").value("rest cleared"))
        .andExpect(jsonPath("$.events[0].actor").value("admin"));
    assertThat(streak()).isZero();

    clear("w1", ADMIN_TOKEN).andExpect(status().isOk()); // nothing to clear: answered as it is
    clear("nobody", ADMIN_TOKEN).andExpect(status().isNotFound());
  }

  @Test
  void removingAWorkerForgetsItsRest() throws Exception {
    failThreeTimes();
    deregister("w1").andExpect(status().isNoContent());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .delete("/api/v1/workers/{id}", "w1").param("force", "true").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNoContent());
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_worker_rest").query(Integer.class).single()).isZero();
  }

  private int streak() {
    return jdbc.sql("SELECT fail_streak FROM tray_worker_rest WHERE worker_id = 'w1'").query(Integer.class).single();
  }
}

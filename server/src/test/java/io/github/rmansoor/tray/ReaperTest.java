package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.registry.Reaper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReaperTest extends ApiTestSupport {

  @Autowired Reaper reaper;

  @Test
  void aSilentWorkerGoesStaleAfterThreeMissedBeatsThenComesBack() throws Exception {
    register(registration("w1")).andExpect(status().isOk());

    clock.advance(Duration.ofSeconds(44));
    assertThat(reaper.run()).isZero();
    clock.advance(Duration.ofSeconds(1));
    assertThat(reaper.run()).isEqualTo(1);
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("STALE"));
    adminGet("/api/v1/environment").andExpect(jsonPath("$.workers.STALE").value(1));

    beat("w1", heartbeat(1, 0)).andExpect(status().isOk()).andExpect(jsonPath("$.workerState").value("ONLINE"));
    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.events[*].reason", contains("heartbeat resumed", "missed 3 heartbeats", "registered")))
        .andExpect(jsonPath("$.events[1].actor").value("reaper"));
  }

  @Test
  void anExpiredLeaseTakesTheWorkerOfflineAndItMustRegisterAgain() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(50));
    reaper.run();
    clock.advance(Duration.ofSeconds(10));
    reaper.run();

    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.state").value("OFFLINE"))
        .andExpect(jsonPath("$.snapshot").isEmpty())
        .andExpect(jsonPath("$.events[0].reason").value("lease expired"));
    beat("w1", heartbeat(1, 0)).andExpect(status().isNotFound());

    register(registration("w1")).andExpect(status().isOk()).andExpect(jsonPath("$.workerState").value("ONLINE"));
  }

  @Test
  void heartbeatsKeepAWorkerOnline() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    for (int i = 1; i <= 10; i++) {
      clock.advance(Duration.ofSeconds(15));
      beat("w1", heartbeat(i, 1)).andExpect(status().isOk());
      assertThat(reaper.run()).isZero();
    }
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"));
  }

  @Test
  void deregisteredWorkersAreLeftAlone() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    clock.advance(Duration.ofHours(1));
    assertThat(reaper.run()).isZero();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("DEREGISTERED"));
  }

  @Test
  void oldEventsArePurged() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    clock.advance(Duration.ofDays(91));
    register(registration("w1")).andExpect(status().isOk());
    reaper.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.events[*].reason", contains("re-registered")));
  }
}

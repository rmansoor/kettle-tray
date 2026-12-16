package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** CWDI-230, CWDI-247: with the default settings Tray doesn't fetch a run's log or details over plain http. */
@TestPropertySource(properties = "tray.dev-mode=true")
class RunLogHttpRefusedTest extends ApiTestSupport {

  @Test
  void anHttpWorkerIsNotAskedForLogsByDefault() throws Exception {
    try (RunLogStub carte = new RunLogStub()) {
      register(registration("w1", "w1", carte.url(), "{}").replace("\"startedAt\":",
          "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"run-details\"],\"startedAt\":")).andExpect(status().isOk());
      beat("w1", heartbeat(1, 1)).andExpect(status().isOk());

      adminGet("/api/v1/runs/{w}/{c}/log", "w1", "b2c1").andExpect(status().isConflict())
          .andExpect(jsonPath("$.error").value("run_log_http_refused"));
      adminGet("/api/v1/runs/{w}/{c}/details", "w1", "b2c1").andExpect(status().isConflict())
          .andExpect(jsonPath("$.error").value("run_details_http_refused"));
      assertThat(carte.calls).isEmpty();
    }
  }
}

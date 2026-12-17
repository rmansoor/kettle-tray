package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.jobs.LogFetcher;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** CWDI-230, CWDI-247: with the default settings Tray doesn't fetch a run's log or details over plain http. */
@TestPropertySource(properties = "tray.dev-mode=true")
class RunLogHttpRefusedTest extends ApiTestSupport {

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry r) {
    r.add("tray.runs.logs.key", () -> Base64.getEncoder().encodeToString(new byte[32]));
  }

  @Autowired LogFetcher fetcher;

  /** CWDI-250: keeping logs follows the same rule, and says why there is none. */
  @Test
  void anHttpWorkersLogIsNotFetchedToKeepItEither() throws Exception {
    try (RunLogStub carte = new RunLogStub()) {
      register(registration("w1", "w1", carte.url(), "{}").replace("\"startedAt\":",
          "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"run-details\"],\"startedAt\":")).andExpect(status().isOk());
      beat("w1", heartbeat(1, 0).replace("\"Running\"", "\"Finished\"")).andExpect(status().isOk());
      assertThat(fetcher.fetchNext()).isTrue();
      adminGet("/api/v1/runs/{w}/{c}/kept", "w1", "b2c1").andExpect(status().isOk())
          .andExpect(jsonPath("$.state").value("wanted")).andExpect(jsonPath("$.reason").value("run_log_http_refused"));
      assertThat(carte.calls).isEmpty();
    }
  }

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

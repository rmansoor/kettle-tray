package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.rmansoor.tray.jobs.LogFetcher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** With a key that can't be used, Tray starts, keeps the run history, and says why there are no logs (CWDI-250). */
@TestPropertySource(properties = "tray.runs.logs.key=not-a-key")
class KeptLogsOffTest extends ApiTestSupport {

  @Autowired LogFetcher fetcher;

  @Test
  void theHistoryStillWorks() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beat("w1", heartbeat(1, 0).replace("\"Running\"", "\"Finished\"")).andExpect(status().isOk());
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[0].state").value("finished"));
    adminGet("/api/v1/runs/{w}/{c}/kept", "w1", "b2c1").andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("off")).andExpect(jsonPath("$.reason").value("bad_key"));
    assertThat(fetcher.fetchNext()).isFalse();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_run_log").query(Long.class).single()).isZero();
  }
}

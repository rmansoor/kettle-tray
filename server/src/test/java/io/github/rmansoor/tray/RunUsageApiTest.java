package io.github.rmansoor.tray;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;

/** CWDI-368: what a heartbeat may carry about a run's own usage, and what it may not break. */
class RunUsageApiTest extends ApiTestSupport {

  private static String beatWith(String run) {
    return """
        {"seq":1,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":3221225472,"heapMaxBytes":8589934592,
         "cpuProcessMillis":8812340,"loadAverage":2.41,"threadCount":188,"uptimeMs":2895000,"slotsInUse":0},
         "runs":[%s]}""".formatted(run);
  }

  @Test
  void anEndedRunMayCarryItsUsage() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beat("w1", beatWith("""
        {"carteId":"b2c1","kind":"job","name":"load_dw","status":"Finished","startedAt":"2026-12-08T09:58:00Z",
         "endedAt":"2026-12-08T10:00:00Z","usage":{"cpuMs":1234,"allocatedBytes":567890}}""")).andExpect(status().isOk());
  }

  @Test
  void aBadFigureOrAFieldTrayDoesntKnowYetDoesntCostTheHeartbeat() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beat("w1", beatWith("""
        {"carteId":"b2c1","kind":"job","name":"load_dw","status":"Finished","usage":{"cpuMs":-1},
         "somethingNewer":{"a":1}}""")).andExpect(status().isOk());
  }
}

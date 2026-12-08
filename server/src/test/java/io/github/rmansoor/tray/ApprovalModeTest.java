package io.github.rmansoor.tray;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "tray.approval-required=true")
class ApprovalModeTest extends ApiTestSupport {

  @Test
  void newWorkersWaitInPending() throws Exception {
    register(registration("w1")).andExpect(status().isOk()).andExpect(jsonPath("$.workerState").value("PENDING"));
    beat("w1", heartbeat(1, 0))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerState").value("PENDING"))
        .andExpect(jsonPath("$.desiredState").doesNotExist());
    adminGet("/api/v1/environment")
        .andExpect(jsonPath("$.workers.PENDING").value(1))
        .andExpect(jsonPath("$.slots.total").value(0))
        .andExpect(jsonPath("$.approvalRequired").value(true));
  }
}

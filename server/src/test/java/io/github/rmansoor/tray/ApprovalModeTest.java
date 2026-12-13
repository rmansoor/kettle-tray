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

  private org.springframework.test.web.servlet.ResultActions approve(String id) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/v1/workers/{id}/approve", id).header("Authorization", "Bearer " + ADMIN_TOKEN));
  }

  @Test
  void anApprovedWorkerGoesOnlineAndStaysApprovedWhenItRegistersAgain() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    var r = approve("w1").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ONLINE"));
    ContractValidator.assertMatches("Worker", body(r));
    beat("w1", heartbeat(1, 0))
        .andExpect(jsonPath("$.workerState").value("ONLINE"))
        .andExpect(jsonPath("$.desiredState").value("ONLINE"));
    adminGet("/api/v1/environment").andExpect(jsonPath("$.slots.total").value(4));
    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.events[0].reason").value("approved by admin"))
        .andExpect(jsonPath("$.events[0].fromState").value("PENDING"));

    approve("w1").andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.events.length()").value(2));
    register(registration("w1")).andExpect(jsonPath("$.workerState").value("ONLINE"));
  }

  @Test
  void aPendingWorkerCantBeDrainedOnlyApproved() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    // Drain refuses PENDING workers, so the only way in is approve: it lands on the desired state, ONLINE.
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/api/v1/workers/w1/drain").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isConflict());
    approve("w1").andExpect(jsonPath("$.state").value("ONLINE"));
  }

  @Test
  void aPendingWorkerCanBeRejectedAndComesBackPending() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .delete("/api/v1/workers/w1?force=true").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNoContent());
    beat("w1", heartbeat(1, 0)).andExpect(status().isNotFound());
    register(registration("w1")).andExpect(jsonPath("$.workerState").value("PENDING"));
  }

  @Test
  void approvingNeedsAnAdminAndAKnownWorker() throws Exception {
    approve("nobody").andExpect(status().isNotFound());
    register(registration("w1")).andExpect(status().isOk());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/api/v1/workers/w1/approve").header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
  }
}

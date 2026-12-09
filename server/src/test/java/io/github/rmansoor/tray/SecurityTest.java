package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class SecurityTest extends ApiTestSupport {

  @Test
  void noTokenIs401WithAnErrorBody() throws Exception {
    ResultActions r = mvc.perform(get("/api/v1/workers"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.error").value("unauthorized"));
    assertMatches("Error", body(r));
    mvc.perform(post("/api/v1/workers").contentType(MediaType.APPLICATION_JSON).content(registration("w1")))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void wrongTokenIs401() throws Exception {
    mvc.perform(get("/api/v1/workers").header("Authorization", "Bearer not-the-token"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/v1/workers").header("Authorization", "Basic " + ADMIN_TOKEN))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void theRegistrationTokenCannotReadTheRegistry() throws Exception {
    ResultActions r = mvc.perform(get("/api/v1/workers").header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("forbidden"));
    assertMatches("Error", body(r));
    mvc.perform(get("/api/v1/environment").header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
  }

  @Test
  void theAdminTokenCannotRegisterOrHeartbeat() throws Exception {
    mvc.perform(post("/api/v1/workers").header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content(registration("w1")))
        .andExpect(status().isForbidden());
    register(registration("w1")).andExpect(status().isOk());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .put("/api/v1/workers/{id}/heartbeat", "w1").header("Authorization", "Bearer " + ADMIN_TOKEN)
            .contentType(MediaType.APPLICATION_JSON).content(heartbeat(1, 0)))
        .andExpect(status().isForbidden());
  }

  @Test
  void onlyHealthIsOpenAmongActuatorEndpoints() throws Exception {
    mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    mvc.perform(get("/actuator/info")).andExpect(status().isUnauthorized());
    mvc.perform(get("/actuator/info").header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isForbidden());
  }

  @Test
  void pathsOutsideTheApiAreDenied() throws Exception {
    mvc.perform(get("/h2-console").header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isForbidden());
    mvc.perform(get("/actuator/env").header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isForbidden());
  }
}

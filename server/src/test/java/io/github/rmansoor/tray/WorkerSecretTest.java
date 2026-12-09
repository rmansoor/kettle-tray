package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

/** CWDI-182: each worker has its own secret, so the shared registration token can't take over another worker. */
class WorkerSecretTest extends ApiTestSupport {

  private static final String CHOSEN = "worker-chosen-secret-0123456789";

  private ResultActions resetSecret(String id, String token) throws Exception {
    return mvc.perform(post("/api/v1/workers/{id}/reset-secret", id).header("Authorization", "Bearer " + token));
  }

  @Test
  void theFirstRegistrationIssuesASecretOnce() throws Exception {
    ResultActions first = registerWithSecret(registration("w1"), null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerSecret").isString());
    assertMatchesResponse("/workers", "post", 200, body(first));
    assertThat(secrets.get("w1")).hasSizeGreaterThanOrEqualTo(43);

    register(registration("w1")).andExpect(status().isOk()).andExpect(jsonPath("$.workerSecret").doesNotExist());
  }

  @Test
  void aTokenHolderCannotReRegisterAnotherWorkersId() throws Exception {
    register(registration("w1")).andExpect(status().isOk());

    String hijack = registration("w1", "evil", "https://attacker.example:8081", "{}");
    ResultActions missing = registerWithSecret(hijack, null)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("worker_secret_required"));
    assertMatches("Error", body(missing));
    registerWithSecret(hijack, "a-guessed-secret-000000000")
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("worker_secret_mismatch"));

    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.advertisedUrl").value("https://w1.internal:8081"))
        .andExpect(jsonPath("$.name").value("name-w1"));
  }

  @Test
  void theRightSecretReRegistersEvenAfterDeregistering() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    register(registration("w1")).andExpect(status().isOk()).andExpect(jsonPath("$.workerState").value("ONLINE"));
  }

  @Test
  void heartbeatsAndDeregistrationNeedTheSecret() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beatWithSecret("w1", heartbeat(1, 0), null).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("worker_secret_required"));
    beatWithSecret("w1", heartbeat(1, 0), "wrong-secret-0000000000").andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("worker_secret_mismatch"));
    deregisterWithSecret("w1", "wrong-secret-0000000000").andExpect(status().isForbidden());

    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"));
    beat("w1", heartbeat(1, 2)).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
  }

  @Test
  void aWorkerMayBringItsOwnSecret() throws Exception {
    registerWithSecret(registration("w1"), CHOSEN).andExpect(status().isOk()).andExpect(jsonPath("$.workerSecret").doesNotExist());
    beatWithSecret("w1", heartbeat(1, 0), CHOSEN).andExpect(status().isOk());
    registerWithSecret(registration("w1"), null).andExpect(status().isForbidden());
    registerWithSecret(registration("w2"), "too-short").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("invalid_request"));
  }

  @Test
  void anAdminResetLetsTheWorkerRegisterAgainWithANewSecret() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    String old = secrets.get("w1");

    resetSecret("w1", ADMIN_TOKEN).andExpect(status().isNoContent());
    beatWithSecret("w1", heartbeat(1, 0), old).andExpect(status().isNotFound());

    registerWithSecret(registration("w1"), null).andExpect(status().isOk()).andExpect(jsonPath("$.workerSecret").isString());
    assertThat(secrets.get("w1")).isNotEqualTo(old);
    beatWithSecret("w1", heartbeat(2, 0), old).andExpect(status().isForbidden());
    beat("w1", heartbeat(2, 0)).andExpect(status().isOk());

    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.events[?(@.reason == 'secret reset')].actor").value("admin"));
  }

  @Test
  void aResetSecretIsNeverAcceptedBack() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    String old = secrets.get("w1");
    resetSecret("w1", ADMIN_TOKEN).andExpect(status().isNoContent());

    // The running worker still holds the old secret and re-registers with it: it gets a new one instead.
    ResultActions r = registerWithSecret(registration("w1"), old).andExpect(status().isOk())
        .andExpect(jsonPath("$.workerSecret").isString());
    String fresh = secrets.get("w1");
    assertThat(fresh).isNotEqualTo(old);
    assertMatchesResponse("/workers", "post", 200, body(r));
    beatWithSecret("w1", heartbeat(1, 0), old).andExpect(status().isForbidden());
    beatWithSecret("w1", heartbeat(1, 0), fresh).andExpect(status().isOk());
  }

  @Test
  void aChosenSecretAfterAResetMustBeANewOne() throws Exception {
    registerWithSecret(registration("w1"), CHOSEN).andExpect(status().isOk());
    resetSecret("w1", ADMIN_TOKEN).andExpect(status().isNoContent());
    registerWithSecret(registration("w1"), "another-chosen-secret-987654321").andExpect(status().isOk())
        .andExpect(jsonPath("$.workerSecret").doesNotExist());
    beatWithSecret("w1", heartbeat(1, 0), "another-chosen-secret-987654321").andExpect(status().isOk());
  }

  @Test
  void onlyAdminsResetSecrets() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    resetSecret("w1", WORKER_TOKEN).andExpect(status().isForbidden());
    resetSecret("nobody", ADMIN_TOKEN).andExpect(status().isNotFound());
  }

  @Test
  void aRemovedWorkersIdCanBeRegisteredAfresh() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    mvc.perform(delete("/api/v1/workers/{id}", "w1").param("force", "true").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNoContent());
    registerWithSecret(registration("w1"), null).andExpect(status().isOk()).andExpect(jsonPath("$.workerSecret").isString());
  }

  @Test
  void onlyAHashIsStored() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    String stored = jdbc.sql("SELECT secret_hash FROM tray_worker WHERE worker_id = 'w1'").query(String.class).single();
    assertThat(stored).hasSize(64).doesNotContain(secrets.get("w1"));
  }
}

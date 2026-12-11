package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.ResultActions;

class RegistryApiTest extends ApiTestSupport {

  @Test
  void registerReturnsAnOnlineLease() throws Exception {
    ResultActions r = register(registration("carte-worker-7f9c"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerId").value("carte-worker-7f9c"))
        .andExpect(jsonPath("$.workerState").value("ONLINE"))
        .andExpect(jsonPath("$.leaseSeconds").value(60))
        .andExpect(jsonPath("$.heartbeatSeconds").value(15));
    assertMatchesResponse("/workers", "post", 200, body(r));
  }

  @Test
  void reRegisteringUpdatesTheSameWorkerAndKeepsItsHistory() throws Exception {
    register(registration("w1", "worker-01", "https://w1.internal:8081", "{}")).andExpect(status().isOk());
    clock.advance(Duration.ofMinutes(5));
    register(registration("w1", "worker-01-renamed", "https://w1b.internal:8081", "{\"tier\":\"heavy\"}"))
        .andExpect(status().isOk());

    adminGet("/api/v1/workers").andExpect(jsonPath("$.workers", hasSize(1)));
    ResultActions r = adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("worker-01-renamed"))
        .andExpect(jsonPath("$.advertisedUrl").value("https://w1b.internal:8081"))
        .andExpect(jsonPath("$.labels.tier").value("heavy"))
        .andExpect(jsonPath("$.registeredAt").value("2026-12-08T10:05:00Z"))
        .andExpect(jsonPath("$.events[*].reason", contains("re-registered", "registered")));
    assertMatchesResponse("/workers/{id}", "get", 200, body(r));
  }

  @Test
  void registrationIsValidated() throws Exception {
    String missingSlots = registration("w1").replace("\"slots\":4,", "");
    ResultActions r = register(missingSlots)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("invalid_request"))
        .andExpect(jsonPath("$.message").value(containsString("slots")));
    assertMatches("Error", body(r));

    register(registration("bad id!")).andExpect(status().isBadRequest());
    register("{not json").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_request"));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "http://127.0.0.1:8081", "http://localhost:8081", "http://169.254.169.254/latest", "http://[::1]:8081",
      "http://0.0.0.0:8081", "ftp://worker.internal/", "worker-01:8081"})
  void advertisedUrlsTrayMustNotDialAreRejected(String url) throws Exception {
    register(registration("w1", "worker-01", url, "{}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("advertised_url_rejected"));
  }

  @Test
  void heartbeatRenewsTheLeaseAndStoresTheSnapshot() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(15));

    ResultActions ack = beat("w1", heartbeat(1, 3))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerState").value("ONLINE"))
        .andExpect(jsonPath("$.desiredState").value("ONLINE"))
        .andExpect(jsonPath("$.acceptedSeq").value(1));
    assertMatchesResponse("/workers/{id}/heartbeat", "put", 200, body(ack));

    ResultActions worker = adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.lastHeartbeatAt").value("2026-12-08T10:00:15Z"))
        .andExpect(jsonPath("$.leaseExpiresAt").value("2026-12-08T10:01:15Z"))
        .andExpect(jsonPath("$.snapshot.metrics.slotsInUse").value(3))
        // From the run history (CWDI-175): the beat reports one Running run, whatever the slot count says.
        .andExpect(jsonPath("$.snapshot.runningCount").value(1));
    assertMatches("WorkerDetail", body(worker));
  }

  @Test
  void aBeatThatIsNotNewerIsDropped() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    beat("w1", heartbeat(5, 3)).andExpect(status().isOk());
    beat("w1", heartbeat(5, 1)).andExpect(status().isOk()).andExpect(jsonPath("$.acceptedSeq").value(5));
    beat("w1", heartbeat(4, 1)).andExpect(status().isOk()).andExpect(jsonPath("$.acceptedSeq").value(5));
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.snapshot.metrics.slotsInUse").value(3));
  }

  @Test
  void heartbeatFromAnUnknownWorkerIs404SoItRegistersAgain() throws Exception {
    ResultActions r = beat("nobody", heartbeat(1, 0))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").value("unknown_worker"));
    assertMatches("Error", body(r));
  }

  @Test
  void deregisterIsCleanAndRepeatable() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    deregister("w1").andExpect(status().isNoContent());
    deregister("w1").andExpect(status().isNoContent());

    adminGet("/api/v1/workers/{id}", "w1")
        .andExpect(jsonPath("$.state").value("DEREGISTERED"))
        .andExpect(jsonPath("$.leaseExpiresAt").isEmpty())
        .andExpect(jsonPath("$.events[0].toState").value("DEREGISTERED"))
        .andExpect(jsonPath("$.events", hasSize(2)));
    beat("w1", heartbeat(1, 0)).andExpect(status().isNotFound());
    deregister("nobody").andExpect(status().isNotFound());
  }

  @Test
  void adminForceRemovesOnlyOfflineOrDeregisteredWorkers() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    mvc.perform(delete("/api/v1/workers/{id}", "w1").param("force", "true")
            .header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("invalid_state"));

    deregister("w1").andExpect(status().isNoContent());
    mvc.perform(delete("/api/v1/workers/{id}", "w1").param("force", "true")
            .header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNoContent());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(status().isNotFound());
  }

  @Test
  void workersCannotForceRemoveAndAdminsMustSayForce() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    mvc.perform(delete("/api/v1/workers/{id}", "w1").param("force", "true")
            .header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
    mvc.perform(delete("/api/v1/workers/{id}", "w1").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isBadRequest());
  }

  @Test
  void listFiltersByStateLabelAndText() throws Exception {
    register(registration("w1", "worker-01", "https://w1.internal:8081", "{\"region\":\"eu-west\",\"tier\":\"heavy\"}"));
    register(registration("w2", "worker-02", "https://w2.internal:8081", "{\"region\":\"us-east\",\"tier\":\"heavy\"}"));
    register(registration("w3", "batch-03", "https://w3.internal:8081", "{\"region\":\"eu-west\"}"));
    deregister("w3");

    ResultActions all = adminGet("/api/v1/workers")
        .andExpect(jsonPath("$.workers[*].name", contains("batch-03", "worker-01", "worker-02")));
    assertMatchesResponse("/workers", "get", 200, body(all));

    adminGet("/api/v1/workers?state=ONLINE").andExpect(jsonPath("$.workers[*].workerId", contains("w1", "w2")));
    adminGet("/api/v1/workers?state=ONLINE,DEREGISTERED").andExpect(jsonPath("$.workers", hasSize(3)));
    adminGet("/api/v1/workers?label=region=eu-west").andExpect(jsonPath("$.workers[*].workerId", contains("w3", "w1")));
    adminGet("/api/v1/workers?label=region=eu-west&label=tier=heavy")
        .andExpect(jsonPath("$.workers[*].workerId", contains("w1")));
    adminGet("/api/v1/workers?q=BATCH").andExpect(jsonPath("$.workers[*].workerId", contains("w3")));
    adminGet("/api/v1/workers?label=noequals").andExpect(status().isBadRequest());
    adminGet("/api/v1/workers?state=NOPE").andExpect(status().isBadRequest());
  }

  @Test
  void environmentTotalsTheRegistry() throws Exception {
    register(registration("w1")).andExpect(status().isOk());
    register(registration("w2")).andExpect(status().isOk());
    register(registration("w3")).andExpect(status().isOk());
    beat("w1", heartbeat(1, 3)).andExpect(status().isOk());
    deregister("w3");
    clock.advance(Duration.ofSeconds(20));

    ResultActions r = adminGet("/api/v1/environment")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workers.ONLINE").value(2))
        .andExpect(jsonPath("$.workers.DEREGISTERED").value(1))
        .andExpect(jsonPath("$.workers.STALE").value(0))
        .andExpect(jsonPath("$.slots.inUse").value(3))
        .andExpect(jsonPath("$.slots.total").value(8))
        .andExpect(jsonPath("$.oldestHeartbeatAgeSeconds").value(20))
        .andExpect(jsonPath("$.approvalRequired").value(false));
    assertMatchesResponse("/environment", "get", 200, body(r));
  }

  @Test
  void healthIsOpen() throws Exception {
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/actuator/health"))
        .andExpect(status().isOk());
  }
}

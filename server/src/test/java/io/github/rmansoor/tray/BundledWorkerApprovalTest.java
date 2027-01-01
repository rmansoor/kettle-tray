package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.ServerRunApprovalTest.Jwk;
import io.github.rmansoor.tray.config.BundledWorkerProperties;
import io.github.rmansoor.tray.registry.RunKeys;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/**
 * CWDI-330: the worker installed with the server is approved for runs of the Pentaho Server by Tray itself, once, and
 * only with exactly the keys made at the first start, a loopback address, from this machine, server runs only.
 */
class BundledWorkerApprovalTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Jwk ENC;
  private static final Jwk SIG;
  private static final Jwk LONG_ENC;
  private static final Jwk LONG_SIG;

  static {
    try {
      ENC = ServerRunApprovalTest.newKey();
      SIG = ServerRunApprovalTest.newKey();
      LONG_ENC = ServerRunApprovalTest.newKey();
      LONG_SIG = ServerRunApprovalTest.newKey();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static final String LOOPBACK = "http://127.0.0.1:8098";
  private static final String CAPS = "\"signed-dispatch\",\"server-runs-only\"";

  @DynamicPropertySource
  static void bundled(DynamicPropertyRegistry r) {
    r.add("tray.workers.allowed-cidrs", () -> "127.0.0.1/32");
    r.add("tray.bundled-worker.worker-id", () -> "bundled");
    // Written as the worker logs it: groups with spaces.
    r.add("tray.bundled-worker.fingerprint", () -> RunKeys.fingerprint(ENC.kid(), SIG.kid()));
    // CWDI-652: the launcher's second worker, for long runs
    r.add("tray.bundled-worker.others.bundled-long", () -> RunKeys.fingerprint(LONG_ENC.kid(), LONG_SIG.kid()));
  }

  private static String worker(String id, String url, String caps, Jwk enc, Jwk sig) {
    return """
        {"workerId":"%s","name":"%s","advertisedUrl":"%s","pdiVersion":"11.1.0.0-1","cpuCores":4,"slots":3,
         "labels":{},"startedAt":"2026-12-08T09:59:50Z","capabilities":[%s],"runKeys":[%s,%s]}"""
        .formatted(id, id, url, caps, enc.json("enc"), sig.json("sig"));
  }

  private static String worker(String url, Jwk enc, Jwk sig) {
    return worker("bundled", url, CAPS, enc, sig);
  }

  /** Registers with the request changed as given: another caller address, https, a proxy's header. */
  private ResultActions registerAs(String body, Consumer<MockHttpServletRequest> change) throws Exception {
    String id = JSON.readTree(body).path("workerId").asText();
    var request = post("/api/v1/workers").header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body)
        .with(r -> {
          change.accept(r);
          return r;
        });
    if (secrets.get(id) != null) {
      request.header(WorkerSecrets.HEADER, secrets.get(id));
    }
    ResultActions r = mvc.perform(request).andExpect(status().isOk());
    JsonNode lease = JSON.readTree(r.andReturn().getResponse().getContentAsString());
    if (lease.hasNonNull("workerSecret")) {
      secrets.put(id, lease.get("workerSecret").asText());
    }
    return r;
  }

  private JsonNode detail(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/workers/" + id).andExpect(status().isOk())));
  }

  private void assertNotApproved(String id, String why) throws Exception {
    JsonNode d = detail(id);
    assertThat(d.path("serverRuns").path("state").asText()).isEqualTo("needs_approval");
    assertThat(d.path("events").toString()).contains("server runs not approved by Tray itself: " + why);
  }

  @Test
  void theBundledWorkerWithItsOwnKeysIsApprovedByTrayItself() throws Exception {
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {});
    JsonNode sr = detail("bundled").path("serverRuns");
    assertThat(sr.path("state").asText()).isEqualTo("approved");
    assertThat(sr.path("approvedBy").asText()).isEqualTo("bundled setup");
    ContractValidator.assertMatches("WorkerDetail", body(adminGet("/api/v1/workers/bundled")));
    // Registering again with the same keys, e.g. after a restart, keeps it.
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {});
    assertThat(detail("bundled").path("serverRuns").path("state").asText()).isEqualTo("approved");
  }

  @Test
  void theLaunchersWorkerForLongRunsIsApprovedByTrayItselfWithItsOwnKeys() throws Exception {
    registerAs(worker("bundled-long", "http://127.0.0.1:8097", CAPS, LONG_ENC, LONG_SIG), r -> {});
    assertThat(detail("bundled-long").path("serverRuns").path("state").asText()).isEqualTo("approved");
  }

  @Test
  void theWorkerForLongRunsIsntApprovedWithTheFirstWorkersKeys() throws Exception {
    registerAs(worker("bundled-long", "http://127.0.0.1:8097", CAPS, ENC, SIG), r -> {});
    assertNotApproved("bundled-long", "its keys aren't the ones made when the server was installed");
  }

  @Test
  void otherKeysAreNeverApprovedByTrayItself() throws Exception {
    registerAs(worker(LOOPBACK, ServerRunApprovalTest.newKey(), SIG), r -> {});
    assertNotApproved("bundled", "its keys aren't the ones made when the server was installed");
  }

  @Test
  void keysThatReplaceApprovedOnesAreNotApprovedByTrayItself() throws Exception {
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {});
    registerAs(worker(LOOPBACK, ServerRunApprovalTest.newKey(), ServerRunApprovalTest.newKey()), r -> {});
    assertNotApproved("bundled", "its keys aren't the ones made when the server was installed");
  }

  @Test
  void anAddressThatIsntLoopbackIsNeverApprovedByTrayItself() throws Exception {
    registerAs(worker("https://bundled.internal:8098", ENC, SIG), r -> {});
    assertNotApproved("bundled", "its address isn't a loopback address");
  }

  @Test
  void aNameForLoopbackIsntEnough() throws Exception {
    // Refused at registration already: only a literal address counts for a loopback worker.
    register(worker("http://localhost:8098", ENC, SIG)).andExpect(status().isBadRequest());
    adminGet("/api/v1/workers/bundled").andExpect(status().isNotFound());
    assertThat(io.github.rmansoor.tray.registry.ServerRunApprovalsAccess.loopbackAddress("http://localhost:8098"))
        .isFalse();
    assertThat(io.github.rmansoor.tray.registry.ServerRunApprovalsAccess.loopbackAddress("http://[::1]:8098")).isTrue();
    assertThat(io.github.rmansoor.tray.registry.ServerRunApprovalsAccess.loopbackAddress("http://127.0.0.1:8098"))
        .isTrue();
    assertThat(io.github.rmansoor.tray.registry.ServerRunApprovalsAccess.loopbackAddress("http://10.0.0.1:8098"))
        .isFalse();
  }

  @Test
  void aWorkerOnAnotherMachineIsNeverApprovedByTrayItself() throws Exception {
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {
      r.setRemoteAddr("10.20.0.7");
      r.setSecure(true);
    });
    assertNotApproved("bundled", "it didn't register from this machine");
  }

  @Test
  void aCallThroughAProxyOnThisMachineIsNotFromThisMachine() throws Exception {
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {
      r.addHeader("X-Forwarded-Proto", "https");
      r.setSecure(true);
    });
    assertNotApproved("bundled", "it didn't register from this machine");
    registerAs(worker(LOOPBACK, ENC, SIG), r -> r.addHeader("X-Forwarded-For", "10.20.0.7"));
    assertThat(detail("bundled").path("serverRuns").path("state").asText()).isNotEqualTo("approved");
  }

  @Test
  void itIsApprovedByTrayItselfOnlyOnce() throws Exception {
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {});
    mvc.perform(delete("/api/v1/workers/bundled/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk());
    registerAs(worker(LOOPBACK, ENC, SIG), r -> {});
    assertNotApproved("bundled", "Tray approved these keys by itself once already");
  }

  @Test
  void anotherWorkerIdWithTheSameKeysIsLeftToAnAdministrator() throws Exception {
    registerAs(worker("other", LOOPBACK, CAPS, ENC, SIG), r -> {});
    JsonNode d = detail("other");
    assertThat(d.path("serverRuns").path("state").asText()).isEqualTo("needs_approval");
    assertThat(d.path("events").toString()).doesNotContain("by Tray itself");
  }

  @Test
  void aWorkerThatDoesntTakeServerRunsOnlyIsNotApproved() throws Exception {
    registerAs(worker("bundled", LOOPBACK, "\"signed-dispatch\"", ENC, SIG), r -> {});
    assertThat(detail("bundled").path("serverRuns").path("state").asText()).isEqualTo("not_offered");
  }

  @Test
  void theSettingsComeTogetherAndHoldAFingerprint() {
    assertThatThrownBy(() -> new BundledWorkerProperties("bundled", "")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BundledWorkerProperties("", "0123 4567 89ab cdef 0123 4567 89ab cdef"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BundledWorkerProperties("bundled", "not a fingerprint"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new BundledWorkerProperties("", "").configured()).isFalse();
    assertThat(new BundledWorkerProperties("bundled", "0123 4567 89AB CDEF 0123 4567 89ab cdef").fingerprint())
        .isEqualTo("0123456789abcdef0123456789abcdef");
  }
}

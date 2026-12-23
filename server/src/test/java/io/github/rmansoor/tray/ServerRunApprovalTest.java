package io.github.rmansoor.tray;

import io.github.rmansoor.tray.api.Dtos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.registry.RunKeys;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** Server runs need the worker's two keys and a separate approval, which ends when keys, address or labels change. */
class ServerRunApprovalTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** A public P-256 key as a JWK, with its thumbprint as kid. */
  record Jwk(String x, String y, String kid) {
    String json(String use) {
      return "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"%s\",\"y\":\"%s\",\"use\":\"%s\",\"kid\":\"%s\"}"
          .formatted(x, y, use, kid);
    }
  }

  static Jwk newKey() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"));
    ECPublicKey k = (ECPublicKey) g.generateKeyPair().getPublic();
    String x = b64(k.getW().getAffineX());
    String y = b64(k.getW().getAffineY());
    String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
    String kid = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
    return new Jwk(x, y, kid);
  }

  private static String b64(BigInteger n) {
    byte[] raw = n.toByteArray();
    byte[] fixed = new byte[32];
    int from = Math.max(0, raw.length - 32);
    System.arraycopy(raw, from, fixed, 32 - (raw.length - from), raw.length - from);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(fixed);
  }

  private static String worker(String url, String labels, String capabilities, String runKeys) {
    return """
        {"workerId":"w1","name":"w1","advertisedUrl":"%s","pdiVersion":"11.1.0.0-1","cpuCores":8,"slots":4,
         "labels":%s,"startedAt":"2026-12-08T09:59:50Z","capabilities":[%s]%s}"""
        .formatted(url, labels, capabilities, runKeys == null ? "" : ",\"runKeys\":[" + runKeys + "]");
  }

  private static final String URL = "https://w1.internal:8081";
  private static final String LABELS = "{\"region\":\"eu\"}";
  private static final String CAPS = "\"signed-dispatch\",\"server-runs-only\"";

  private static String keys(Jwk enc, Jwk sig) {
    return enc.json("enc") + "," + sig.json("sig");
  }

  private JsonNode serverRuns() throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/workers/w1").andExpect(status().isOk()))).path("serverRuns");
  }

  private ResultActions approve(String fingerprint) throws Exception {
    return mvc.perform(put("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"" + fingerprint + "\"}"));
  }

  private String approved(Jwk enc, Jwk sig) throws Exception {
    register(worker(URL, LABELS, CAPS, keys(enc, sig))).andExpect(status().isOk());
    String fp = serverRuns().path("fingerprint").asText();
    approve(fp).andExpect(status().isOk()).andExpect(jsonPath("$.serverRuns.state").value("approved"));
    return fp;
  }

  private void assertEnded(String state, String why) throws Exception {
    assertThat(serverRuns().path("state").asText()).isEqualTo(state);
    JsonNode events = JSON.readTree(body(adminGet("/api/v1/workers/w1"))).path("events");
    assertThat(events.toString()).contains("server runs approval ended: " + why);
  }

  @Test
  void aWorkerWithoutKeysGetsNoServerRuns() throws Exception {
    register(worker(URL, LABELS, CAPS, null)).andExpect(status().isOk());
    JsonNode sr = serverRuns();
    assertThat(sr.path("state").asText()).isEqualTo("not_offered");
    assertThat(sr.path("reason").asText()).contains("offers no keys");
    approve("0000").andExpect(status().isConflict());
  }

  @Test
  void anAdministratorApprovesTheKeysWhoseFingerprintTheyCompared() throws Exception {
    Jwk enc = newKey();
    Jwk sig = newKey();
    register(worker(URL, LABELS, CAPS, keys(enc, sig))).andExpect(status().isOk());
    JsonNode sr = serverRuns();
    assertThat(sr.path("state").asText()).isEqualTo("needs_approval");
    String fp = RunKeys.fingerprint(enc.kid(), sig.kid());
    assertThat(sr.path("fingerprint").asText()).isEqualTo(fp).matches("([0-9a-f]{4} ){7}[0-9a-f]{4}");

    approve(RunKeys.fingerprint(newKey().kid(), sig.kid())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("fingerprint_mismatch"));
    assertThat(serverRuns().path("state").asText()).isEqualTo("needs_approval");

    // Written as people copy it: upper case, no spaces.
    approve(fp.replace(" ", "").toUpperCase()).andExpect(status().isOk())
        .andExpect(jsonPath("$.serverRuns.state").value("approved"))
        .andExpect(jsonPath("$.serverRuns.approvedBy").value("admin"));
    approve(fp).andExpect(status().isConflict());
    ContractValidator.assertMatches("WorkerDetail", body(adminGet("/api/v1/workers/w1")));
  }

  @Test
  void onlyAnAdministratorApproves() throws Exception {
    register(worker(URL, LABELS, CAPS, keys(newKey(), newKey()))).andExpect(status().isOk());
    mvc.perform(put("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"" + serverRuns().path("fingerprint").asText()
            + "\"}")).andExpect(status().isForbidden());
    mvc.perform(put("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"x\"}")).andExpect(status().isForbidden());
    assertThat(serverRuns().path("state").asText()).isEqualTo("needs_approval");
  }

  @Test
  void theSameKeysAddressAndLabelsKeepTheApproval() throws Exception {
    Jwk enc = newKey();
    Jwk sig = newKey();
    approved(enc, sig);
    // Lost contact and registered again, labels in another order.
    register(worker(URL, "{\"region\":\"eu\"}", CAPS, sig.json("sig") + "," + enc.json("enc"))).andExpect(status().isOk());
    assertThat(serverRuns().path("state").asText()).isEqualTo("approved");
  }

  @Test
  void newKeysEndTheApproval() throws Exception {
    Jwk sig = newKey();
    approved(newKey(), sig);
    register(worker(URL, LABELS, CAPS, keys(newKey(), sig))).andExpect(status().isOk());
    assertEnded("needs_approval", "its keys changed");
  }

  /** After the keys are replaced: whoever still has the old keys gets no approval with them. */
  @Test
  void replacedKeysAreRefusedFromThenOn() throws Exception {
    Jwk oldEnc = newKey();
    Jwk oldSig = newKey();
    String old = approved(oldEnc, oldSig);
    mvc.perform(delete("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk());
    register(worker(URL, LABELS, CAPS, keys(newKey(), newKey()))).andExpect(status().isOk());
    approve(old).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("fingerprint_mismatch"));
    approve(serverRuns().path("fingerprint").asText()).andExpect(status().isOk());
    // The old keys come back: no approval, and the new one ends, because the worker can't be told from the other.
    register(worker(URL, LABELS, CAPS, keys(oldEnc, oldSig))).andExpect(status().isOk());
    assertEnded("needs_approval", "its keys changed");
  }

  @Test
  void anotherAddressEndsTheApproval() throws Exception {
    Jwk enc = newKey();
    Jwk sig = newKey();
    approved(enc, sig);
    register(worker("https://w1-new.internal:8081", LABELS, CAPS, keys(enc, sig))).andExpect(status().isOk());
    assertEnded("needs_approval", "its address changed");
  }

  @Test
  void otherLabelsEndTheApproval() throws Exception {
    Jwk enc = newKey();
    Jwk sig = newKey();
    approved(enc, sig);
    register(worker(URL, "{\"region\":\"eu\",\"steps\":\"all\"}", CAPS, keys(enc, sig))).andExpect(status().isOk());
    assertEnded("needs_approval", "its labels changed");
  }

  @Test
  void aWorkerThatNoLongerTakesServerRunsOnlyLosesTheApproval() throws Exception {
    Jwk enc = newKey();
    Jwk sig = newKey();
    approved(enc, sig);
    register(worker(URL, LABELS, "\"signed-dispatch\"", keys(enc, sig))).andExpect(status().isOk());
    assertEnded("not_offered", "it no longer takes server runs only");
  }

  @Test
  void resettingTheSecretEndsTheApproval() throws Exception {
    approved(newKey(), newKey());
    mvc.perform(post("/api/v1/workers/w1/reset-secret").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNoContent());
    assertEnded("needs_approval", "its secret was reset");
  }

  @Test
  void anAdministratorEndsTheApproval() throws Exception {
    approved(newKey(), newKey());
    mvc.perform(delete("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.serverRuns.state").value("needs_approval"));
    assertEnded("needs_approval", "an administrator ended it");
  }

  private void job(String id, String state, String sourceType, String worker, String owner, String requestedBy, int seq)
      throws Exception {
    java.time.OffsetDateTime now = java.time.OffsetDateTime.now(clock);
    jdbc.sql("""
            INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, parameters, variables,
              required_labels, priority, max_attempts, attempts, submitted_at, submitted_by, worker_id, dispatched_at,
              started_at, run_id, owner_name, requested_by)
            VALUES (?, ?, 'trans', ?, ?, '/x.ktr', '{}', '{}', '{}', 5, 1, 1, ?, 'pentaho-server', ?, ?, ?, ?, ?, ?)""")
        .params(id, state, "p-" + id, sourceType, now, worker, now.minusSeconds(seq + 10L),
            "RUNNING".equals(state) ? now.minusSeconds(seq) : null, "server".equals(sourceType) ? "run-" + id : null,
            owner, requestedBy)
        .update();
  }

  /** CWDI-384: ending the approval stops no run, so the answer lists the server runs still going there, to stop them. */
  @Test
  void endingTheApprovalListsTheServerRunsStillGoing() throws Exception {
    approved(newKey(), newKey());
    job("a", "RUNNING", "server", "w1", "suzy", "suzy", 1);
    job("b", "DISPATCHED", "server", "w1", null, "pat", 2);
    job("c", "RUNNING", "file", "w1", "suzy", null, 3);        // not a server run
    job("d", "RUNNING", "server", "elsewhere", "suzy", "suzy", 4); // another worker
    job("e", "FINISHED", "server", "w1", "suzy", "suzy", 5);  // ended

    String answer = body(mvc.perform(delete("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.serverRuns.state").value("needs_approval"))
        .andExpect(jsonPath("$.serverRuns.stillGoing.length()").value(2))
        .andExpect(jsonPath("$.serverRuns.stillGoing[0].jobId").value("a"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[0].runId").value("run-a"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[0].ownerName").value("suzy"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[0].state").value("running"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[1].jobId").value("b"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[1].ownerName").value("pat"))
        .andExpect(jsonPath("$.serverRuns.stillGoing[1].state").value("dispatched"))
        .andExpect(jsonPath("$.serverRuns.more").doesNotExist()));
    ContractValidator.assertMatchesResponse("/workers/{id}/server-runs", "delete", 200, answer);
    assertThat(answer).doesNotContain("pentaho-server");
    // Only that answer carries it.
    assertThat(serverRuns().has("stillGoing")).isFalse();
  }

  @Test
  void aWorkerWithNoServerRunsGoingAnswersWithoutAList() throws Exception {
    approved(newKey(), newKey());
    mvc.perform(delete("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.serverRuns.stillGoing").doesNotExist())
        .andExpect(jsonPath("$.serverRuns.more").doesNotExist());
  }

  @Test
  void theListStopsAtTwoHundredAndSaysThereAreMore() throws Exception {
    approved(newKey(), newKey());
    for (int i = 0; i < Dtos.ServerRuns.STILL_GOING_MAX + 1; i++) {
      job("j" + i, "RUNNING", "server", "w1", "suzy", "suzy", i);
    }
    mvc.perform(delete("/api/v1/workers/w1/server-runs").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.serverRuns.stillGoing.length()").value(Dtos.ServerRuns.STILL_GOING_MAX))
        .andExpect(jsonPath("$.serverRuns.more").value(true));
  }

  @Test
  void aWorkerThatCantCheckTraysSignatureGetsNoServerRuns() throws Exception {
    register(worker(URL, LABELS, "\"server-runs-only\"", keys(newKey(), newKey()))).andExpect(status().isOk());
    assertThat(serverRuns().path("state").asText()).isEqualTo("not_offered");
    approve(serverRuns().path("fingerprint").asText()).andExpect(status().isConflict());
  }

  @Test
  void aWorkerOnPlainHttpGetsNoServerRuns() throws Exception {
    register(worker("http://w1.internal:8081", LABELS, CAPS, keys(newKey(), newKey()))).andExpect(status().isOk());
    assertThat(serverRuns().path("state").asText()).isEqualTo("not_secure");
    approve(serverRuns().path("fingerprint").asText()).andExpect(status().isConflict());
  }

  @Test
  void keysTheServerWouldRefuseAreRefusedAndNothingIsStored() throws Exception {
    Jwk a = newKey();
    Jwk b = newKey();
    String[] bad = {
        a.json("enc").replace("}", ",\"d\":\"AAAA\"}") + "," + b.json("sig"),     // a private part
        a.json("enc").replace("P-256", "P-384") + "," + b.json("sig"),             // another curve
        a.json("enc").replace(a.kid(), b.kid()) + "," + b.json("sig"),             // a kid that isn't its thumbprint
        a.json("enc") + "," + a.json("sig"),                                       // one key for both uses
        a.json("enc"),                                                             // only one
        a.json("enc") + "," + b.json("enc"),                                       // two for one use
        a.json("enc").replace(a.y(), a.x()) + "," + b.json("sig"),                 // not a point on the curve
    };
    for (String keys : bad) {
      register(worker(URL, LABELS, CAPS, keys)).andExpect(status().isBadRequest());
    }
    adminGet("/api/v1/workers/w1").andExpect(status().isNotFound());
  }

  @Test
  void theFingerprintCoversBothKeys() throws Exception {
    Jwk a = newKey();
    Jwk b = newKey();
    assertThat(RunKeys.fingerprint(a.kid(), b.kid())).isNotEqualTo(RunKeys.fingerprint(b.kid(), a.kid()))
        .isNotEqualTo(RunKeys.fingerprint(a.kid(), newKey().kid()));
    assertThat(Arrays.asList(RunKeys.fingerprint(a.kid(), b.kid()).split(" "))).hasSize(8);
  }
}

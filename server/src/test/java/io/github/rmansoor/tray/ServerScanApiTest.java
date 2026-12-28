package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.ActiveScans;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Scan runs of the Pentaho Server (CWDI-513): a data service scan whose pipeline the worker claims from the server, as
 * for any run of the server. Tray places it on a worker approved for such runs only, and tells the server about it at
 * {@code /jobs/by-run/{runId}} while the rows flow, so the server can answer the worker's claim.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.rows.max-rows=1000",
    "tray.rows.max-bytes=1000000",
    "tray.rows.max-seconds=60",
    "tray.rows.scan-wait-seconds=1",
    "tray.fairness.submit-on-behalf=pipelines",
    "tray.server-runs.servers.pipelines=https://pentaho.internal:8443/pentaho"})
class ServerScanApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PIPELINES = "test-pipelines-token-0001";
  private static final String SCHEDULER = "test-scheduler-token-0002";
  private static final String END_OK = "{\"end\":true,\"rows\":%d,\"truncated\":false,\"stoppedBy\":null,"
      + "\"error\":null,\"pushDown\":{\"state\":\"applied\"}}\n";

  @Autowired ActiveScans scans;

  private RunLogStub serverWorker;
  private RunLogStub plainWorker;

  @BeforeEach
  void workers() throws Exception {
    serverWorker = new RunLogStub();
    serverWorker.binary = call -> ScanRowsApiTest.arrow(1, 3, END_OK.formatted(3));
    register("""
        {"workerId":"srv","name":"srv","advertisedUrl":"%s","pdiVersion":"11.1.0.0-1","cpuCores":8,"slots":4,
         "labels":{},"startedAt":"2026-12-08T09:59:50Z","capabilities":["signed-dispatch","rows","server-runs-only"],
         "runKeys":[%s,%s]}""".formatted(serverWorker.url(), ServerRunApprovalTest.newKey().json("enc"),
        ServerRunApprovalTest.newKey().json("sig"))).andExpect(status().isOk());
    beat("srv", heartbeat(1, 0)).andExpect(status().isOk());
    plainWorker = new RunLogStub();
    register(registration("plain", "plain", plainWorker.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\",\"rows\"],\"startedAt\":"))
        .andExpect(status().isOk());
    beat("plain", heartbeat(1, 0)).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    serverWorker.close();
    plainWorker.close();
  }

  private void approve(String id) throws Exception {
    String fp = JSON.readTree(body(adminGet("/api/v1/workers/{id}", id))).at("/serverRuns/fingerprint").asText();
    mvc.perform(put("/api/v1/workers/{id}/server-runs", id).header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"" + fp + "\"}")).andExpect(status().isOk());
  }

  private static String serverScan(String runId, String extra) {
    return """
        {"source":{"type":"server","path":"/public/hds/sales.ktr","kettle":"11.1"},"step":"Output","format":"arrow",
         "runId":"%s","requestedBy":"suzy",
         "scan":{"service":"main.sales","version":"1.0","owner":"suzy","project":"main",
                 "columns":[{"name":"id","type":"BIGINT"},{"name":"name","type":"VARCHAR","nullable":true}],
                 "pushDown":{"step":"Output","filters":[]},"limit":10}%s}""".formatted(runId, extra);
  }

  private ResultActions scan(String token, String body) throws Exception {
    return mvc.perform(post("/api/v1/rows").contentType(MediaType.APPLICATION_JSON).content(body)
        .header("Authorization", "Bearer " + token));
  }

  private ResultActions byRun(String token, String runId) throws Exception {
    return mvc.perform(get("/api/v1/jobs/by-run/{runId}", runId).header("Authorization", "Bearer " + token));
  }

  @Test
  void aServerScanGoesToAnApprovedWorkerThatClaimsItFromTheServer() throws Exception {
    approve("srv");
    String runId = UUID.randomUUID().toString();
    AtomicReference<String> seenByServer = new AtomicReference<>();
    serverWorker.binary = call -> {
      // While the rows flow, the server asks Tray who has the run, to answer that worker's claim.
      try {
        seenByServer.set(body(byRun(PIPELINES, runId).andExpect(status().isOk())));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      return ScanRowsApiTest.arrow(1, 3, END_OK.formatted(3));
    };
    byte[] answer = scan(PIPELINES, serverScan(runId, "")).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsByteArray();
    assertThat(ScanRowsApiTest.read(answer).ids()).containsExactly(1L, 2L, 3L);

    assertThat(serverWorker.calls).hasSize(1);
    assertThat(plainWorker.calls).as("a worker for other jobs never gets a run of the server").isEmpty();
    JsonNode ask = JSON.readTree(serverWorker.calls.get(0).body());
    assertThat(ask.at("/source/type").asText()).isEqualTo("server");
    assertThat(ask.at("/source").has("path")).as("the worker gets the pipeline from the server").isFalse();
    assertThat(ask.get("runId").asText()).isEqualTo(runId);
    assertThat(ask.get("attempt").asInt()).isEqualTo(1);
    assertThat(ask.get("serverUrl").asText()).isEqualTo("https://pentaho.internal:8443/pentaho");
    assertThat(ask.has("parameters")).isFalse();
    assertThat(ask.at("/scan/service").asText()).isEqualTo("main.sales");

    JsonNode job = JSON.readTree(seenByServer.get());
    assertThat(job.get("runId").asText()).isEqualTo(runId);
    assertThat(job.get("state").asText()).isEqualTo("RUNNING");
    assertThat(job.get("origin").asText()).isEqualTo("scan");
    assertThat(job.get("requestedBy").asText()).isEqualTo("suzy");
    assertThat(job.get("owner").asText()).as("counted for the person in fair sharing").isEqualTo("suzy");
    assertThat(job.at("/assignment/workerId").asText()).isEqualTo("srv");
    assertThat(job.at("/assignment/attempt").asInt()).isEqualTo(1);
    assertThat(job.at("/assignment/encryptionKey").isObject()).isTrue();

    assertThat(scans.size()).as("gone when the rows end").isZero();
    byRun(PIPELINES, runId).andExpect(status().isNotFound());
  }

  @Test
  void aServerScanThatAskedForItSaysItWasCutAtTheRowLimit() throws Exception {
    approve("srv");
    String atLimit = "{\"end\":true,\"rows\":3,\"truncated\":true,\"stoppedBy\":\"maxRows\",\"error\":null}\n";
    serverWorker.binary = call -> ScanRowsApiTest.arrow(1, 3, atLimit);
    String asked = serverScan(UUID.randomUUID().toString(), ",\"maxRows\":3")
        .replace("\"limit\":10}", "\"limit\":10,\"cutAtRowLimit\":true}");
    ScanRowsApiTest.Read cut = ScanRowsApiTest.read(scan(PIPELINES, asked).andExpect(status().isOk()).andReturn()
        .getResponse().getContentAsByteArray());
    assertThat(cut.ids()).containsExactly(1L, 2L, 3L);
    assertThat(cut.end().get("cut").asBoolean()).isTrue();
    assertThat(cut.end().get("stoppedBy").asText()).isEqualTo("maxRows");
    assertThat(cut.end().get("error").asText()).as("still an error for a caller that didn't ask")
        .startsWith("the scan reached maxRows");
    assertThat(JSON.readTree(serverWorker.calls.get(0).body()).at("/scan").has("cutAtRowLimit"))
        .as("the worker needs nothing new").isFalse();

    ScanRowsApiTest.Read plain = ScanRowsApiTest.read(scan(PIPELINES,
        serverScan(UUID.randomUUID().toString(), ",\"maxRows\":3")).andExpect(status().isOk()).andReturn()
        .getResponse().getContentAsByteArray());
    assertThat(plain.end().has("cut")).as("without asking, the usual failure").isFalse();

    serverWorker.binary = call -> ScanRowsApiTest.arrow(1, 3, END_OK.formatted(3));
    String again = serverScan(UUID.randomUUID().toString(), ",\"maxRows\":3")
        .replace("\"limit\":10}", "\"limit\":10,\"cutAtRowLimit\":true}");
    ScanRowsApiTest.Read whole = ScanRowsApiTest.read(scan(PIPELINES, again).andExpect(status().isOk()).andReturn()
        .getResponse().getContentAsByteArray());
    assertThat(whole.end().has("cut")).as("a scan under the limit is whole").isFalse();
    assertThat(whole.end().get("error").isNull()).isTrue();
  }

  @Test
  void onlyARunOfTheServerMayAskForACutResult() throws Exception {
    scan(ADMIN_TOKEN, serverScan("x", "").replace("{\"type\":\"server\",\"path\":\"/public/hds/sales.ktr\","
        + "\"kettle\":\"11.1\"}", "{\"type\":\"file\",\"path\":\"/etl/orders.ktr\"}")
        .replace("\"runId\":\"x\",\"requestedBy\":\"suzy\",", "")
        .replace("\"limit\":10}", "\"limit\":10,\"cutAtRowLimit\":true}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("cutAtRowLimit")));
  }

  @Test
  void withoutAnApprovedWorkerThereIsNoServerScan() throws Exception {
    scan(PIPELINES, serverScan(UUID.randomUUID().toString(), "")).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("no_worker"));
    assertThat(serverWorker.calls).isEmpty();
    assertThat(plainWorker.calls).isEmpty();
  }

  @Test
  void onlyAServerNamedInTheSettingsSendsServerScans() throws Exception {
    approve("srv");
    scan(SCHEDULER, serverScan(UUID.randomUUID().toString(), "")).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("server_runs_not_allowed"));
    scan(ADMIN_TOKEN, serverScan(UUID.randomUUID().toString(), "")).andExpect(status().isForbidden());
    assertThat(serverWorker.calls).isEmpty();
  }

  @Test
  void aServerScanCarriesNoValuesAndNamesItsRun() throws Exception {
    approve("srv");
    scan(PIPELINES, serverScan(UUID.randomUUID().toString(), ",\"parameters\":{\"A\":\"1\"}"))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("values_not_allowed"));
    scan(PIPELINES, serverScan(UUID.randomUUID().toString(), "").replace("\"requestedBy\":\"suzy\",", ""))
        .andExpect(status().isBadRequest());
    scan(PIPELINES, serverScan(UUID.randomUUID().toString(), "").replace(",\"kettle\":\"11.1\"", ""))
        .andExpect(status().isBadRequest());
    // ...and the other way round: a file scan with server parts.
    scan(PIPELINES, serverScan(UUID.randomUUID().toString(), "")
        .replace("{\"type\":\"server\",\"path\":\"/public/hds/sales.ktr\",\"kettle\":\"11.1\"}",
            "{\"type\":\"file\",\"path\":\"/etl/sales.ktr\"}"))
        .andExpect(status().isBadRequest());
    assertThat(serverWorker.calls).isEmpty();
  }

  @Test
  void aWorkerForServerRunsOnlyGetsNoOtherScan() throws Exception {
    approve("srv");
    String file = serverScan(UUID.randomUUID().toString(), "")
        .replace("{\"type\":\"server\",\"path\":\"/public/hds/sales.ktr\",\"kettle\":\"11.1\"}",
            "{\"type\":\"file\",\"path\":\"/etl/sales.ktr\"}")
        .replaceAll("\"runId\":\"[^\"]+\",\"requestedBy\":\"suzy\",", "");
    plainWorker.binary = call -> ScanRowsApiTest.arrow(1, 2, END_OK.formatted(2));
    scan(PIPELINES, file).andExpect(status().isOk());
    assertThat(plainWorker.calls).hasSize(1);
    assertThat(serverWorker.calls).isEmpty();
  }

  @Test
  void aRunIdIsUsedOnce() throws Exception {
    approve("srv");
    String runId = UUID.randomUUID().toString();
    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + PIPELINES)
        .contentType(MediaType.APPLICATION_JSON).content("""
            {"kind":"trans","name":"load","runId":"%s","requestedBy":"suzy","origin":"DESIGNER","needsAllSteps":false,
             "source":{"type":"server","path":"/home/suzy/load.ktr","kettle":"11.1"}}""".formatted(runId)))
        .andExpect(status().isCreated());
    scan(PIPELINES, serverScan(runId, "")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("run_id_used"));
  }

  /** Only the token named in tray.fairness.submit-on-behalf counts a scan for the person it names (CWDI-513). */
  @Test
  void onlyTheTokenWithTheRightCountsAScanForAnotherPerson() throws Exception {
    assertThat(countedFor(SCHEDULER)).as("another named token can't act for others").isEqualTo("scheduler");
    assertThat(countedFor(SUBMIT_TOKEN)).as("nor can the default submit token").isEqualTo("submitter");
    assertThat(countedFor(PIPELINES)).as("the token with the right counts it for the person").isEqualTo("suzy");
  }

  private String countedFor(String token) throws Exception {
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    byte[] one = ScanRowsApiTest.arrow(1, 3, END_OK.formatted(3));
    plainWorker.hold = release;
    plainWorker.holdAfter = one.length / 2;
    plainWorker.binary = call -> one;
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      String body = serverScan("", "").replace("{\"type\":\"server\",\"path\":\"/public/hds/sales.ktr\",\"kettle\":\"11.1\"}",
          "{\"type\":\"file\",\"path\":\"/etl/sales.ktr\"}").replace("\"runId\":\"\",", "")
          .replace("\"requestedBy\":\"suzy\",", "");
      var f = pool.submit(() -> scan(token, body).andReturn());
      long until = System.currentTimeMillis() + 10_000;
      while (scans.size() < 1 && System.currentTimeMillis() < until) {
        Thread.sleep(20);
      }
      assertThat(scans.size()).isEqualTo(1);
      String owner = scans.ofOwner("suzy") == 1 ? "suzy" : scans.ofOwner("scheduler") == 1 ? "scheduler"
          : scans.ofOwner("submitter") == 1 ? "submitter" : "someone else";
      release.countDown();
      assertThat(f.get(20, java.util.concurrent.TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
      return owner;
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }
}

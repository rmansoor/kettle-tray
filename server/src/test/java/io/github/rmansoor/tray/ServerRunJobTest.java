package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.DispatchTest.StubCarte;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.JobSupervisor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Jobs whose pipeline comes from the Pentaho Server: submitted once, sent to approved workers, no text stored. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.workers.connect-timeout=300ms",
    "tray.workers.read-timeout=5s",
    "tray.server-runs.trusted-proxies=192.0.2.10,2001:db8::/64",
    "tray.server-runs.servers.pipelines=https://pentaho.internal:8443/pentaho/"})
class ServerRunJobTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PIPELINES = "test-pipelines-token-0001";
  private static final String SCHEDULER = "test-scheduler-token-0002";
  private static final String SECRET = "jdbc:secret-value-4711";

  @Autowired Dispatcher dispatcher;
  @Autowired JobSupervisor supervisor;

  private final Map<String, StubCarte> cartes = new HashMap<>();
  private final Map<String, Long> seqs = new HashMap<>();

  @AfterEach
  void stopCartes() {
    cartes.values().forEach(c -> c.server.stop(0));
  }

  private StubCarte worker(String id, String pdi, boolean approve) throws Exception {
    StubCarte c = new StubCarte();
    cartes.put(id, c);
    registerWithNewKeys(id, c, pdi);
    beatRuns(id, "");
    if (approve) {
      approve(id);
    }
    return c;
  }

  private void registerWithNewKeys(String id, StubCarte c, String pdi) throws Exception {
    register("""
        {"workerId":"%s","name":"%s","advertisedUrl":"%s","pdiVersion":"%s","cpuCores":8,"slots":4,"labels":{},
         "startedAt":"2026-12-08T09:59:50Z","capabilities":["signed-dispatch","server-runs-only"],"runKeys":[%s,%s]}"""
        .formatted(id, id, c.url(), pdi, ServerRunApprovalTest.newKey().json("enc"), ServerRunApprovalTest.newKey().json("sig")))
        .andExpect(status().isOk());
  }

  private void approve(String id) throws Exception {
    String fp = JSON.readTree(body(adminGet("/api/v1/workers/{id}", id))).at("/serverRuns/fingerprint").asText();
    mvc.perform(put("/api/v1/workers/{id}/server-runs", id).header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"fingerprint\":\"" + fp + "\"}")).andExpect(status().isOk());
  }

  private void beatRuns(String id, String runs) throws Exception {
    beat(id, """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":0},"runs":[%s]}"""
        .formatted(seqs.merge(id, 1L, Long::sum), runs)).andExpect(status().isOk());
  }

  private static String run(String runId, String extra) {
    return """
        {"kind":"trans","name":"load","runId":"%s","requestedBy":"suzy","origin":"DESIGNER","needsAllSteps":false,
         "source":{"type":"server","path":"/home/suzy/load.ktr","kettle":"11.1"}%s}""".formatted(runId, extra);
  }

  private ResultActions submit(String token, String body) throws Exception {
    return mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private String queued(String extra) throws Exception {
    return JSON.readTree(body(submit(PIPELINES, run(UUID.randomUUID().toString(), extra)).andExpect(status().isCreated())))
        .get("jobId").asText();
  }

  private JsonNode job(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
  }

  private JsonNode attempts(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}/attempts", id).andExpect(status().isOk()))).get("attempts");
  }

  /** Every text Tray stored about jobs and runs. */
  private String stored() {
    List<String> all = new ArrayList<>();
    for (String table : new String[] {"tray_job", "tray_job_attempt", "tray_run"}) {
      jdbc.sql("SELECT error, error_code FROM " + table).query((rs, i) -> table + ": " + rs.getString(1) + " / " + rs.getString(2))
          .list().forEach(all::add);
    }
    jdbc.sql("SELECT placement FROM tray_job WHERE placement IS NOT NULL").query(String.class).list().forEach(all::add);
    return String.join("\n", all);
  }

  @Test
  void aRunIsQueuedOnceHoweverOftenItIsSent() throws Exception {
    String runId = UUID.randomUUID().toString();
    String first = body(submit(PIPELINES, run(runId, "")).andExpect(status().isCreated()));
    ContractValidator.assertMatches("Job", first);
    JsonNode j = JSON.readTree(first);
    assertThat(j.get("runId").asText()).isEqualTo(runId);
    assertThat(j.at("/source/kettle").asText()).isEqualTo("11.1");
    assertThat(j.get("requestedBy").asText()).isEqualTo("suzy");
    assertThat(j.get("needsAllSteps").asBoolean()).isFalse();

    submit(PIPELINES, run(runId, "")).andExpect(status().isOk())
        .andExpect(jsonPath("$.jobId").value(j.get("jobId").asText()));
    submit(PIPELINES, run(runId.toUpperCase(), "")).andExpect(status().isOk());
    for (String other : new String[] {
        run(runId, ",\"priority\":7"), run(runId, ",\"maxAttempts\":2"), run(runId, ",\"timeoutSeconds\":60"),
        run(runId, ",\"requiredLabels\":{\"a\":\"b\"}"), run(runId, "").replace("suzy\",\"origin", "pat\",\"origin"),
        run(runId, "").replace("DESIGNER", "SCHEDULE"), run(runId, "").replace("load.ktr", "other.ktr"),
        run(runId, "").replace("11.1", "10.1"), run(runId, "").replace("\"needsAllSteps\":false,", ""),
        run(runId, ",\"preview\":true")}) {
      submit(PIPELINES, other).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("run_id_used"));
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job").query(Integer.class).single()).isEqualTo(1);
  }

  @Test
  void aPreviewIsMarkedAndOnlyAServerSourceMayAskForOne() throws Exception {
    String id = queued(",\"preview\":true");
    String shown = body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk()));
    ContractValidator.assertMatches("Job", shown);
    assertThat(JSON.readTree(shown).get("preview").asBoolean()).isTrue();
    assertThat(job(queued("")).has("preview")).as("absent for every other job").isFalse();
    submit(PIPELINES, """
        {"kind":"trans","source":{"type":"file","path":"/etl/load.ktr"},"preview":true}""")
        .andExpect(status().isBadRequest());
  }

  @Test
  void twoAtTheSameMomentAreOneJob() throws Exception {
    String runId = UUID.randomUUID().toString();
    try (var pool = Executors.newFixedThreadPool(8)) {
      List<Callable<String>> calls = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        calls.add(() -> {
          var r = submit(PIPELINES, run(runId, "")).andReturn().getResponse();
          return r.getStatus() + " " + JSON.readTree(r.getContentAsString()).path("jobId").asText();
        });
      }
      List<String> answers = new ArrayList<>();
      for (var f : pool.invokeAll(calls)) {
        answers.add(f.get());
      }
      assertThat(answers.stream().filter(a -> a.startsWith("201 "))).hasSize(1);
      assertThat(answers.stream().filter(a -> a.startsWith("200 "))).hasSize(7);
      assertThat(answers.stream().map(a -> a.substring(4)).distinct()).hasSize(1);
    }
  }

  @Test
  void whatDoesntBelongInAServerRunIsRefused() throws Exception {
    String id = UUID.randomUUID().toString();
    submit(PIPELINES, run(id, ",\"parameters\":{\"P\":\"v\"}")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("values_not_allowed"));
    submit(PIPELINES, run(id, ",\"variables\":{\"V\":\"v\"}")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("values_not_allowed"));
    submit(PIPELINES, run("not-a-uuid", "")).andExpect(status().isBadRequest());
    submit(PIPELINES, run(id, "").replace("\"runId\":\"" + id + "\",", "")).andExpect(status().isBadRequest());
    submit(PIPELINES, run(id, "").replace(",\"kettle\":\"11.1\"", "")).andExpect(status().isBadRequest());
    submit(PIPELINES, run(id, "").replace("\"requestedBy\":\"suzy\",", "")).andExpect(status().isBadRequest());
    submit(PIPELINES, "{\"kind\":\"trans\",\"runId\":\"" + id + "\",\"source\":{\"type\":\"file\",\"path\":\"/a.ktr\"}}")
        .andExpect(status().isBadRequest());
    for (String noServer : new String[] {SCHEDULER, SUBMIT_TOKEN, ADMIN_TOKEN}) {
      submit(noServer, run(id, "")).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("server_unknown"));
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job").query(Integer.class).single()).isZero();
  }

  @Test
  void onlyAnApprovedWorkerWithTheServersKettleGetsIt() throws Exception {
    StubCarte old = worker("old", "10.1.0.2-301", true);
    StubCarte fresh = worker("fresh", "11.1.0.0-1", false);
    String id = queued("");
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(job(id).get("placement").asText()).startsWith("waiting:").contains("needs 11.1").contains("approval");
    // An administrator has to approve a worker: the code says so, and names no worker (CWDI-328).
    assertThat(job(id).get("waitingCode").asText()).isEqualTo("setting_missing");

    approve("fresh");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(old.bodies).isEmpty();
    JsonNode sent = fresh.bodies.get(0);
    assertThat(sent.get("runId").asText()).isEqualTo(job(id).get("runId").asText());
    assertThat(sent.get("attempt").asInt()).isEqualTo(1);
    assertThat(sent.get("serverUrl").asText()).isEqualTo("https://pentaho.internal:8443/pentaho");
    assertThat(sent.toString()).as("only the server tells the worker what to run").doesNotContain("load.ktr")
        .doesNotContain("suzy").doesNotContain("parameters").doesNotContain("variables");
  }

  @Test
  void aRefusedRunWaitsForAWorkerThatOnlyNeedsApproval() throws Exception {
    worker("a", "11.1.0.0-1", true).status = 500;
    StubCarte b = worker("b", "11.1.0.0-1", false);
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    approve("b");
    dispatcher.dispatchOnce();
    assertThat(b.bodies).hasSize(1);
  }

  @Test
  void aRunTheWorkerCantStartFailsWithItsReasonAndNoSentence() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    StubCarte b = worker("b", "11.1.0.0-1", true);
    a.status = 422;
    b.status = 422;
    a.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_steps_failed\",\"message\":\"" + SECRET + "\"}";
    b.answer = a.answer;
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("errorCode").asText()).isEqualTo("start_steps_failed");
    assertThat(a.bodies.size() + b.bodies.size()).as("CWDI-387: one worker asked, not the next").isEqualTo(1);
    assertThat(stored()).doesNotContain(SECRET);
  }

  @Test
  void aRunWhoseConnectorTypeTheWorkerTookBackNamesTheType() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 422;
    a.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_connector_off\",\"message\":\"" + SECRET + "\","
        + "\"types\":[\"CONNECTOR_POSTGRESQL\",\"../etc\",\"CONNECTOR_POSTGRESQL\",7]}";
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("errorCode").asText()).isEqualTo("start_connector_off");
    assertThat(j.get("missingPlugins")).as("CWBA-817: connector type ids only, once").hasSize(1);
    assertThat(j.get("missingPlugins").get(0).asText()).isEqualTo("CONNECTOR_POSTGRESQL");
    assertThat(a.bodies).hasSize(1);
    assertThat(stored()).doesNotContain(SECRET);
  }

  @Test
  void aRunWhoseConnectorTypeTheWorkerCouldNotFetchNamesTheType() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 422;
    a.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_connector_unavailable\",\"message\":\"" + SECRET
        + "\",\"types\":[\"CONNECTOR_POSTGRESQL\",\"../etc\"]}";
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("errorCode").asText()).isEqualTo("start_connector_unavailable");
    assertThat(j.get("missingPlugins")).as("CWBA-818: connector type ids only").hasSize(1);
    assertThat(j.get("missingPlugins").get(0).asText()).isEqualTo("CONNECTOR_POSTGRESQL");
    assertThat(a.bodies).hasSize(1);
    assertThat(stored()).doesNotContain(SECRET);
  }

  @Test
  void typesComeOnlyWithTheConnectorReason() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 422;
    a.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_steps_failed\",\"message\":\"x\","
        + "\"types\":[\"CONNECTOR_POSTGRESQL\"]}";
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("errorCode").asText()).isEqualTo("start_steps_failed");
    assertThat(j.get("missingPlugins")).as("absent").isNull();
  }

  private static final String UNREACHABLE = "{\"error\":\"server_unreachable\",\"message\":\"" + SECRET + "\"}";

  @Test
  void aWorkerThatCantReachTheServerIsAskedAgainAfterAPause() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 503;
    a.answer = UNREACHABLE;
    String id = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    assertThat(a.bodies).as("not at once").hasSize(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("errorCode").asText()).isEqualTo("server_unreachable");
    assertThat(j.get("attempts").asInt()).isZero();
    assertThat(j.get("waitingCode").asText()).isEqualTo("server_unreachable");
    assertThat(j.get("placement").asText()).contains("asked again soon")
        .startsWith("waiting: workers can't reach the Pentaho Server since 2026-12-08T10:00:00Z; Tray gives up at 2026-12-08T10:15:00Z");

    clock.advance(java.time.Duration.ofSeconds(31));
    beatRuns("a", "");
    a.status = 200;
    a.answer = "{\"carteId\":\"a-1\",\"name\":\"load\"}";
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(a.bodies.get(1).get("attempt").asInt()).isEqualTo(2);
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job WHERE server_unreachable_since IS NULL AND paused_workers IS NULL")
        .query(Integer.class).single()).as("the next trouble gets its full time").isEqualTo(1);
    assertThat(stored()).doesNotContain(SECRET);
  }

  private static final String BUSY = "{\"error\":\"server_unreachable\",\"busy\":true,\"retryAfterSeconds\":40,"
      + "\"message\":\"" + SECRET + "\"}";

  /**
   * CWDI-435: a server over its claim limit answers 429 with Retry-After, and the worker passes that on. It is busy,
   * not unreachable: the worker is asked again after Retry-After, and Tray's give-up clock doesn't start.
   */
  @Test
  void aBusyServerIsAskedAgainAfterItsRetryAfterAndIsntUnreachable() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 503;
    a.answer = BUSY;
    String id = queued("");
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("errorCode").asText()).isEqualTo("server_busy");
    assertThat(j.get("waitingCode").asText()).isEqualTo("all_busy");
    assertThat(j.get("placement").asText()).contains("the Pentaho Server is busy").doesNotContain("can't reach");
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_job WHERE server_unreachable_since IS NULL").query(Integer.class)
        .single()).as("no give-up clock").isEqualTo(1);

    clock.advance(java.time.Duration.ofSeconds(39));
    beatRuns("a", "");
    dispatcher.dispatchOnce();
    assertThat(a.bodies).as("not before Retry-After").hasSize(1);
    clock.advance(java.time.Duration.ofSeconds(2));
    beatRuns("a", "");
    dispatcher.dispatchOnce();
    assertThat(a.bodies).hasSize(2);

    // busy for longer than tray.server-runs.give-up-after: still waiting, not failed
    for (int i = 0; i < 30; i++) {
      clock.advance(java.time.Duration.ofSeconds(41));
      beatRuns("a", "");
      dispatcher.dispatchOnce();
    }
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    a.status = 200;
    a.answer = "{\"carteId\":\"a-1\",\"name\":\"load\"}";
    clock.advance(java.time.Duration.ofSeconds(41));
    beatRuns("a", "");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(stored()).doesNotContain(SECRET);
  }

  @Test
  void anotherWorkerIsTriedAtOnce() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 503;
    a.answer = UNREACHABLE;
    queued("");
    dispatcher.dispatchOnce();
    StubCarte b = worker("b", "11.1.0.0-1", true);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(b.bodies).hasSize(1);
  }

  @Test
  void aServerThatStaysAwayEndsTheRunWithACode() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 503;
    a.answer = UNREACHABLE;
    String id = queued("");
    dispatcher.dispatchOnce();
    int minutes = 0;
    while (job(id).get("state").asText().equals("QUEUED") && minutes < 60) {
      clock.advance(java.time.Duration.ofMinutes(1));
      minutes++;
      beatRuns("a", "");
      dispatcher.dispatchOnce();
    }
    assertThat(minutes).isEqualTo(15);
    assertThat(job(id).get("state").asText()).isEqualTo("FAILED");
    assertThat(job(id).get("errorCode").asText()).isEqualTo("server_unreachable");
    assertThat(a.bodies.size()).as("pauses grow").isBetween(5, 8);
    assertThat(attempts(id).findValuesAsText("counted")).containsOnly("false");
  }

  @Test
  void overPlainHttpFromAnotherMachineThereAreNoServerRuns() throws Exception {
    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + PIPELINES).with(r -> {
      r.setRemoteAddr("192.0.2.9");
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(run(UUID.randomUUID().toString(), "")))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("link_not_secure"));
    // Nor its run's worker and keys.
    mvc.perform(get("/api/v1/jobs/by-run/{runId}", UUID.randomUUID().toString()).header("Authorization", "Bearer " + PIPELINES)
        .with(r -> {
          r.setRemoteAddr("192.0.2.9");
          return r;
        })).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("link_not_secure"));
    String keys = ServerRunApprovalTest.newKey().json("enc") + "," + ServerRunApprovalTest.newKey().json("sig");
    for (boolean https : new boolean[] {false, true}) {
      String id = https ? "far-https" : "far-http";
      mvc.perform(post("/api/v1/workers").header("Authorization", "Bearer " + WORKER_TOKEN).secure(https).with(r -> {
        r.setRemoteAddr("192.0.2.9");
        return r;
      }).contentType(MediaType.APPLICATION_JSON).content("""
          {"workerId":"%s","name":"far","advertisedUrl":"http://127.0.0.1:1","pdiVersion":"11.1.0.0-1","cpuCores":8,"slots":4,
           "labels":{},"startedAt":"2026-12-08T09:59:50Z","capabilities":["signed-dispatch","server-runs-only"],
           "runKeys":[%s]}""".formatted(id, keys))).andExpect(status().isOk());
      adminGet("/api/v1/workers/{id}", id).andExpect(jsonPath("$.serverRuns.state")
          .value(https ? "needs_approval" : "not_offered"));
    }
  }

  /** Worker A asks the server for the run and then refuses: B must get a number of its own, or B couldn't ask. */
  @Test
  void everyDispatchHasAHigherNumberAndARefusalStillCostsNoAttempt() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 500;
    a.answer = "{\"error\":\"failed\",\"message\":\"" + SECRET + "\"}";
    String id = queued(",\"maxAttempts\":2");
    dispatcher.dispatchOnce();
    assertThat(a.bodies.get(0).get("attempt").asInt()).isEqualTo(1);
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    assertThat(job(id).get("attempts").asInt()).isZero();

    StubCarte b = worker("b", "11.1.0.0-1", true);
    b.answer = "{\"carteId\":\"b-1\",\"name\":\"load\"}";
    dispatcher.dispatchOnce();
    assertThat(b.bodies.get(0).get("attempt").asInt()).isEqualTo(2);
    assertThat(job(id).get("attempts").asInt()).isEqualTo(1);
    // A refusal keeps a worker out only for a while (CWDI-328); A is drained, so B gets the job again below.
    mvc.perform(post("/api/v1/workers/a/drain").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().is2xxSuccessful());

    // B is lost: the first attempt that counts. One is left, so the job is queued again, and then it isn't.
    for (int dispatch = 3; dispatch <= 4; dispatch++) {
      clock.advance(java.time.Duration.ofMinutes(3));
      beatRuns("b", "");
      supervisor.superviseOnce();
      JsonNode j = job(id);
      assertThat(j.get("errorCode").asText()).isEqualTo("not_reported");
      if (dispatch == 3) {
        assertThat(j.get("state").asText()).isEqualTo("QUEUED");
        dispatcher.dispatchOnce();
        assertThat(b.bodies.get(1).get("attempt").asInt()).isEqualTo(3);
      } else {
        assertThat(j.get("state").asText()).isEqualTo("LOST");
      }
    }
    JsonNode all = attempts(id);
    assertThat(all.findValuesAsText("dispatch")).containsExactly("1", "2", "3");
    assertThat(all.findValuesAsText("counted")).containsExactly("false", "true", "true");
    assertThat(all.findValuesAsText("errorCode")).containsExactly("run_refused", "not_reported", "not_reported");
    assertThat(stored()).doesNotContain(SECRET);
  }

  /** The worker asks the server inside Tray's call, and the server asks Tray: the dispatch must be there by then. */
  @Test
  void theDispatchIsStoredBeforeTheWorkerIsCalled() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    String id = queued("");
    JsonNode[] seen = new JsonNode[1];
    String runId = job(id).get("runId").asText();
    a.whileAnswering = () -> seen[0] = byRun(runId);
    dispatcher.dispatchOnce();
    assertThat(a.failure).isNull();
    assertThat(seen[0].get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(seen[0].get("workerId").asText()).isEqualTo("a");
    assertThat(seen[0].at("/assignment/workerId").asText()).isEqualTo("a");
    assertThat(seen[0].at("/assignment/attempt").asInt()).isEqualTo(1);
    assertThat(seen[0].at("/assignment/encryptionKey/use").asText()).isEqualTo("enc");
    assertThat(seen[0].at("/assignment/signingKey/use").asText()).isEqualTo("sig");
    ContractValidator.assertMatches("Job", seen[0].toString());
    assertThat(job(id).has("assignment")).as("only for the submitter that asks by run id").isFalse();
  }

  @Test
  void theServerSeesTheWorkerOnlyWhileItHasTheRun() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.status = 500;
    String runId = job(queued("")).get("runId").asText();
    assertThat(byRun(runId).has("assignment")).as("waiting").isFalse();
    int[] first = new int[1];
    a.whileAnswering = () -> first[0] = byRun(runId).at("/assignment/attempt").asInt();
    dispatcher.dispatchOnce();
    assertThat(first[0]).isEqualTo(1);
    assertThat(byRun(runId).has("assignment")).as("refused").isFalse();

    worker("b", "11.1.0.0-1", true);
    dispatcher.dispatchOnce();
    assertThat(byRun(runId).at("/assignment/workerId").asText()).isEqualTo("b");
    assertThat(byRun(runId).at("/assignment/attempt").asInt()).isEqualTo(2);
    cancel(byRun(runId).get("jobId").asText()).andExpect(status().isOk());
    assertThat(byRun(runId).has("assignment")).as("cancelled").isFalse();
  }

  @Test
  void otherKeysThanAtTheDispatchAreNotGiven() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    String runId = job(queued("")).get("runId").asText();
    dispatcher.dispatchOnce();
    assertThat(byRun(runId).has("assignment")).isTrue();
    registerWithNewKeys("a", a, "11.1.0.0-1");
    assertThat(byRun(runId).has("assignment")).as("not approved").isFalse();
    approve("a");
    assertThat(byRun(runId).has("assignment")).as("approved, but not the keys of this dispatch").isFalse();
  }

  @Test
  void someoneElsesRunLooksLikeNone() throws Exception {
    String runId = job(queued("")).get("runId").asText();
    String unknown = body(asks(PIPELINES, UUID.randomUUID().toString()).andExpect(status().isNotFound()));
    assertThat(body(asks(SCHEDULER, runId).andExpect(status().isNotFound()))).isEqualTo(unknown);
    assertThat(body(asks(PIPELINES, "nonsense").andExpect(status().isNotFound()))).isEqualTo(unknown);
    asks(ADMIN_TOKEN, runId).andExpect(status().isForbidden());
    asks(WORKER_TOKEN, runId).andExpect(status().isForbidden());
    asks(PIPELINES, runId).andExpect(status().isOk())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
            .string("Cache-Control", "no-store"));
  }

  @Test
  void cancellingTwiceIsFineAndAnEndedJobSaysSo() throws Exception {
    String id = queued("");
    cancel(id).andExpect(status().isOk());
    String again = body(cancel(id).andExpect(status().isOk()));
    assertThat(JSON.readTree(again).get("state").asText()).isEqualTo("CANCELLED");
    assertThat(JSON.readTree(again).get("errorCode").asText()).isEqualTo("cancelled");

    worker("a", "11.1.0.0-1", true);
    String done = queued("");
    dispatcher.dispatchOnce();
    beatRuns("a", """
        {"carteId":"carte-1","kind":"trans","name":"load","status":"Finished","startedAt":"2026-12-08T10:00:01Z",
         "endedAt":"2026-12-08T10:00:09Z","trayJobId":"%s"}""".formatted(done));
    cancel(done).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("invalid_state"));
  }

  private ResultActions cancel(String id) throws Exception {
    return mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + PIPELINES));
  }

  private ResultActions asks(String token, String runId) throws Exception {
    return mvc.perform(get("/api/v1/jobs/by-run/{runId}", runId).header("Authorization", "Bearer " + token));
  }

  private JsonNode byRun(String runId) throws Exception {
    return JSON.readTree(body(asks(PIPELINES, runId).andExpect(status().isOk())));
  }

  @Test
  void kettlesTextIsNeverStored() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    a.numbered = true;
    String failed = queued("");
    dispatcher.dispatchOnce();
    beatRuns("a", """
        {"carteId":"carte-1","kind":"trans","name":"load","status":"Finished (with errors)","error":"%s",
         "startedAt":"2026-12-08T10:00:01Z","endedAt":"2026-12-08T10:00:09Z","trayJobId":"%s"}""".formatted(SECRET, failed));
    assertThat(job(failed).get("state").asText()).isEqualTo("FAILED");
    assertThat(job(failed).get("error").isNull()).isTrue();
    assertThat(job(failed).get("errorCode").asText()).isEqualTo("run_failed");
    // The same run again, without the job's id.
    beatRuns("a", """
        {"carteId":"carte-1","kind":"trans","name":"load","status":"Finished (with errors)","error":"%s",
         "startedAt":"2026-12-08T10:00:01Z","endedAt":"2026-12-08T10:00:09Z"}""".formatted(SECRET));

    a.status = 400;
    a.numbered = false;
    a.answer = "{\"error\":\"invalid\",\"message\":\"" + SECRET + "\"}";
    String rejected = queued("");
    dispatcher.dispatchOnce();
    assertThat(job(rejected).get("errorCode").asText()).isEqualTo("run_rejected");

    a.status = 500;
    String refused = queued("");
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    // It waits for a worker that starts it (CWDI-328); the server's own waiting limit ends it.
    assertThat(job(refused).get("state").asText()).isEqualTo("QUEUED");
    assertThat(job(refused).get("errorCode").asText()).isEqualTo("run_refused");
    assertThat(job(refused).get("waitingCode").asText()).isEqualTo("workers_refused");

    assertThat(stored()).contains("run_failed").contains("run_rejected").doesNotContain(SECRET);
    ContractValidator.assertMatches("Job", body(adminGet("/api/v1/jobs/{id}", failed)));
  }

  @Test
  void otherJobsDontGoToAWorkerForServerRunsOnly() throws Exception {
    StubCarte a = worker("a", "11.1.0.0-1", true);
    String id = JSON.readTree(body(submit(PIPELINES, "{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/a.ktr\"}}")
        .andExpect(status().isCreated()))).get("jobId").asText();
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(a.bodies).isEmpty();
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    assertThat(job(id).get("placement").asText()).contains("takes runs of the Pentaho Server only");
    assertThat(job(id).get("waitingCode").asText()).isEqualTo("no_matching_worker");
  }

  private int submitFrom(String address, String... forwardedProto) throws Exception {
    var request = post("/api/v1/jobs").header("Authorization", "Bearer " + PIPELINES).with(r -> {
      r.setRemoteAddr(address);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(run(UUID.randomUUID().toString(), ""));
    for (String value : forwardedProto) {
      request.header("X-Forwarded-Proto", value);
    }
    return mvc.perform(request).andReturn().getResponse().getStatus();
  }

  /** Anyone can send the header; only a proxy named in the settings is believed. */
  @Test
  void aCallerCantClaimHttpsItself() throws Exception {
    for (String stranger : new String[] {"192.0.2.9", "10.0.0.7", "192.168.1.5", "172.16.0.3", "2001:db9::1"}) {
      assertThat(submitFrom(stranger, "https")).as(stranger).isEqualTo(409);
      assertThat(submitFrom(stranger)).as(stranger).isEqualTo(409);
    }
    assertThat(submitFrom("192.0.2.10", "https")).as("the proxy").isEqualTo(201);
    assertThat(submitFrom("2001:db8::7", "https")).as("the proxy").isEqualTo(201);
    assertThat(submitFrom("192.0.2.10", "http")).as("the proxy says http").isEqualTo(409);
    assertThat(submitFrom("192.0.2.10")).as("the proxy says nothing").isEqualTo(409);
    assertThat(submitFrom("192.0.2.10", "https", "http")).as("one value from the caller").isEqualTo(409);
    assertThat(submitFrom("192.0.2.10", "https, http")).as("one value from the caller").isEqualTo(409);
    assertThat(submitFrom("127.0.0.1")).as("this machine").isEqualTo(201);
    assertThat(submitFrom("127.0.0.1", "http")).as("a proxy here that got it over http").isEqualTo(409);
    assertThat(submitFrom("127.0.0.1", "https")).as("a proxy here that isn't named").isEqualTo(409);
  }

  @Test
  void otherJobsKeepTheirTextAndHaveNoNewCode() throws Exception {
    String id = JSON.readTree(body(submit(PIPELINES, "{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/a.ktr\"}}")
        .andExpect(status().isCreated()))).get("jobId").asText();
    String answer = body(mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + PIPELINES))
        .andExpect(status().isOk()));
    assertThat(JSON.readTree(answer).get("error").asText()).isEqualTo("cancelled by pipelines");
    assertThat(JSON.readTree(answer).has("errorCode")).isFalse();
    assertThat(JSON.readTree(answer).has("runId")).isFalse();
  }
}

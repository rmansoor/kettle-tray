package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.tray.jobs.Dispatcher;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** Dispatch end to end against stub Cartes on 127.0.0.1 (CWDI-189). */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "tray.carte.allow-http=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8,192.0.2.0/24",
    "tray.workers.connect-timeout=300ms",
    "tray.workers.read-timeout=1s",
    "tray.fairness.submit-on-behalf=pentaho"})
class DispatchTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired Dispatcher dispatcher;
  @Autowired io.github.rmansoor.tray.jobs.JobService jobService;
  @Autowired io.github.rmansoor.tray.jobs.JobSupervisor supervisor;
  @Autowired io.github.rmansoor.tray.registry.Reaper reaper;
  @Autowired io.github.rmansoor.tray.registry.WorkerSecrets workerSecrets;
  @Autowired io.github.rmansoor.tray.registry.WorkerRepository workerRepo;
  @Autowired io.github.rmansoor.tray.config.TrayProperties props;
  @Autowired io.github.rmansoor.tray.runs.RunService runService;
  @Autowired io.github.rmansoor.tray.events.RunEventBuffer eventBuffer;
  @Autowired io.github.rmansoor.tray.jobs.JobRepository jobRepo;
  @Autowired io.github.rmansoor.tray.jobs.CarteClient carteClient;
  @Autowired org.springframework.transaction.support.TransactionTemplate txTemplate;
  @Autowired io.github.rmansoor.tray.registry.WorkerRest workerRest;
  @Autowired io.github.rmansoor.tray.jobs.StrayRuns strayRuns;

  /** A Carte that answers /kettle/trayRun as told, and keeps what it was sent. */
  static final class StubCarte {
    final HttpServer server;
    final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    final List<String> auth = new CopyOnWriteArrayList<>();
    /** X-Tray-Signature and raw body of every trayRun / trayStop call (CWDI-217). */
    final List<String[]> signed = new CopyOnWriteArrayList<>();
    final List<JsonNode> trayStops = new CopyOnWriteArrayList<>();
    /** Path and query of every stopTrans / stopJob call. */
    final List<String> stops = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile String answer = "{\"carteId\":\"carte-1\",\"name\":\"load_dw\"}";
    /** Answers each run with an id of its own: carte-1, carte-2, ... */
    volatile boolean numbered;
    volatile long delayMs;
    /** Runs after a trayRun call arrived and before it is answered; {@link #failure} keeps what it threw. */
    volatile org.junit.jupiter.api.function.Executable whileAnswering;
    volatile Throwable failure;

    StubCarte() throws IOException {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext("/kettle/trayRun", ex -> {
        byte[] raw = ex.getRequestBody().readAllBytes();
        signed.add(new String[] {ex.getRequestHeaders().getFirst("X-Tray-Signature"), ex.getRequestURI().getPath(),
            new String(raw, StandardCharsets.UTF_8)});
        bodies.add(JSON.readTree(raw));
        auth.add(ex.getRequestHeaders().getFirst("Authorization"));
        try {
          Thread.sleep(delayMs);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (whileAnswering != null) {
          try {
            whileAnswering.execute();
          } catch (Throwable e) {
            failure = e;
          }
        }
        String text = numbered ? "{\"carteId\":\"carte-" + bodies.size() + "\",\"name\":\"load_dw\"}" : answer;
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
      });
      server.createContext("/kettle/trayStop", ex -> {
        byte[] raw = ex.getRequestBody().readAllBytes();
        signed.add(new String[] {ex.getRequestHeaders().getFirst("X-Tray-Signature"), ex.getRequestURI().getPath(),
            new String(raw, StandardCharsets.UTF_8)});
        trayStops.add(JSON.readTree(raw));
        byte[] b = "{\"stopped\":true}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
      });
      for (String stop : new String[] {"/kettle/stopTrans", "/kettle/stopJob"}) {
        server.createContext(stop, ex -> {
          stops.add(ex.getRequestURI().getPath() + "?" + ex.getRequestURI().getQuery());
          byte[] b = "<?xml version=\"1.0\"?><webresult><result>OK</result><message>stopped</message></webresult>"
              .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, b.length);
          ex.getResponseBody().write(b);
          ex.close();
        });
      }
      server.start();
    }

    String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }
  }

  private final Map<String, StubCarte> cartes = new HashMap<>();
  private final Map<String, Long> seqs = new HashMap<>();

  @BeforeEach
  void noCartes() {
    cartes.clear();
    seqs.clear();
  }

  @AfterEach
  void stopCartes() {
    cartes.values().forEach(c -> c.server.stop(0));
  }

  private StubCarte worker(String id, int slotsInUse) throws Exception {
    StubCarte c = new StubCarte();
    cartes.put(id, c);
    register(registration(id, id, c.url(), "{\"region\":\"eu\"}")).andExpect(status().isOk());
    beatRuns(id, slotsInUse, "");
    return c;
  }

  private void beatRuns(String id, int slotsInUse, String runsJson) throws Exception {
    long seq = seqs.merge(id, 1L, Long::sum);
    beat(id, """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":%d},"runs":[%s]}"""
        .formatted(seq, slotsInUse, runsJson)).andExpect(status().isOk());
  }

  private static String run(String carteId, String jobId, String status, String endedAt) {
    return """
        {"carteId":"%s","kind":"trans","name":"load_dw","status":"%s","startedAt":"2026-12-08T10:00:01Z"%s,
         "trayJobId":"%s"}""".formatted(carteId, status, endedAt == null ? "" : ",\"endedAt\":\"" + endedAt + "\"", jobId);
  }

  private String submit(String extra) throws Exception {
    String body = """
        {"kind":"trans","source":{"type":"file","path":"/etl/load_dw.ktr"},
         "parameters":{"DB_PASSWORD":"s3cret"},"variables":{"REGION":"eu"}%s}""".formatted(extra == null ? "" : "," + extra);
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()));
    return JSON.readTree(answer).get("jobId").asText();
  }

  private JsonNode job(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
  }

  @Test
  void valuesWaitForAWorkerWithHttpsOrOnThisMachine() throws Exception {
    // 192.0.2.0/24 is set aside for documentation: nothing answers there.
    register(registration("far", "far", "http://192.0.2.10:8081", "{}")).andExpect(status().isOk());
    beatRuns("far", 0, "");
    String withValues = submit(null);
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(withValues);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("placement").asText()).startsWith("waiting:").contains("far has an http:// address")
        .contains("tray.dispatch.values-allow-http");
    assertThat(JSON.readTree(body(adminGet("/api/v1/jobs/{id}/placement", withValues))).get("workerId").isNull()).isTrue();

    StubCarte near = worker("near", 0);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(near.bodies.get(0).at("/parameters/DB_PASSWORD").asText()).isEqualTo("s3cret");
    assertThat(job(withValues).get("workerId").asText()).isEqualTo("near");
  }

  @Test
  void aJobWithoutValuesStillGoesOverHttp() throws Exception {
    register(registration("far", "far", "http://192.0.2.10:8081", "{}")).andExpect(status().isOk());
    beatRuns("far", 0, "");
    String id = JSON.readTree(body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/a.ktr\"}}"))
        .andExpect(status().isCreated()))).get("jobId").asText();
    dispatcher.dispatchOnce();
    assertThat(JSON.readTree(body(adminGet("/api/v1/jobs/{id}/attempts", id))).toString()).as("Tray tried it").contains("\"far\"");
  }

  private String submitFor(String owner, String name) {
    return jobService.submit(new io.github.rmansoor.tray.api.Dtos.JobSubmission("trans",
        new io.github.rmansoor.tray.api.Dtos.JobSource("file", "/etl/" + name + ".ktr", null), name, null, null, null, null,
        null, null, null, owner, null), "pentaho").job().jobId();
  }

  /**
   * CWDI-432: the stress test's case. Owners take turns within one priority, also for a job queued while a dispatch
   * pass is starting others: each start takes the head of the queue as it is then, not a snapshot from the pass's start.
   */
  @Test
  void aSecondOwnersJobQueuedDuringAPassGoesNext() throws Exception {
    StubCarte w = worker("w1", 0);
    w.numbered = true;
    String a1 = submitFor("team-a", "a1");
    String a2 = submitFor("team-a", "a2");
    String a3 = submitFor("team-a", "a3");
    String[] b1 = new String[1];
    w.whileAnswering = () -> {
      if (b1[0] == null) {
        b1[0] = submitFor("team-b", "b1"); // arrives while Tray starts a1
      }
    };
    assertThat(dispatcher.dispatchOnce()).isEqualTo(4);
    assertThat(w.failure).isNull();
    assertThat(w.bodies).extracting(b -> b.get("trayJobId").asText()).containsExactly(a1, b1[0], a2, a3);
  }

  @Test
  void aJobGoesToTheLeastUsedWorkerAndFollowsItsRun() throws Exception {
    StubCarte busy = worker("busy", 3);
    StubCarte idle = worker("idle", 0);
    String id = submit(null);

    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(busy.bodies).isEmpty();
    assertThat(idle.bodies).hasSize(1);
    JsonNode sent = idle.bodies.get(0);
    assertThat(sent.get("trayJobId").asText()).isEqualTo(id);
    assertThat(sent.get("kind").asText()).isEqualTo("trans");
    assertThat(sent.at("/source/path").asText()).isEqualTo("/etl/load_dw.ktr");
    assertThat(sent.at("/parameters/DB_PASSWORD").asText()).as("values go to Carte, in the body").isEqualTo("s3cret");
    assertThat(sent.at("/variables/REGION").asText()).isEqualTo("eu");
    assertThat(idle.auth.get(0)).isEqualTo("Basic " + Base64.getEncoder()
        .encodeToString("cluster:cluster-pass".getBytes(StandardCharsets.UTF_8)));

    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(j.get("workerId").asText()).isEqualTo("idle");
    assertThat(j.get("carteId").asText()).isEqualTo("carte-1");
    assertThat(j.get("attempts").asInt()).isEqualTo(1);
    assertThat(j.get("placement").asText()).startsWith("idle: 4 of 4 slots free");
    ContractValidator.assertMatches("Job", j.toString());
    assertThat(dispatcher.dispatchOnce()).as("nothing left to send").isZero();

    clock.advance(Duration.ofSeconds(5));
    beatRuns("idle", 1, run("carte-1", id, "Running", null));
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("RUNNING");
    assertThat(j.get("startedAt").asText()).isEqualTo("2026-12-08T10:00:01Z");

    beatRuns("idle", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FINISHED");
    assertThat(j.get("endedAt").asText()).isEqualTo("2026-12-08T10:00:09Z");
    assertThat(j.get("error").isNull()).isTrue();
  }

  @Test
  void aRunThatFinishesEndsItsWorkersFailureCount() throws Exception {
    worker("w1", 0);
    jdbc.sql("INSERT INTO tray_worker_rest (worker_id, fail_streak, rests, rest_failures) VALUES ('w1', 2, 1, 0)")
        .update();
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));
    assertThat(failStreak("w1")).isZero();
    assertThat(jdbc.sql("SELECT rests FROM tray_worker_rest WHERE worker_id = 'w1'").query(Integer.class).single())
        .isZero();
  }

  @Test
  void aFailedRunFailsTheJobAndOtherRunsCantMoveIt() throws Exception {
    worker("w1", 0);
    worker("w2", 2);
    String id = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");

    // Another run that copied the variable, or a report from the wrong worker, changes nothing.
    beatRuns("w1", 1, run("someone-else", id, "Finished", "2026-12-08T10:00:05Z"));
    beatRuns("w2", 1, run("carte-1", id, "Finished", "2026-12-08T10:00:05Z"));
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");

    beatRuns("w1", 0, run("carte-1", id, "Finished (with errors)", "2026-12-08T10:00:07Z").replace("}",
        ",\"error\":\"Table output: duplicate key\"}"));
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("error").asText()).isEqualTo("Table output: duplicate key");
  }

  /** CWDI-444: a job's memory limit goes to the worker with the run; a job without one sends none. */
  @Test
  void aJobsMemoryLimitGoesToTheWorker() throws Exception {
    StubCarte w = worker("w1", 0);
    w.numbered = true;
    String limited = submit("\"memoryLimitMb\":512");
    String plain = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(2);
    JsonNode first = w.bodies.stream().filter(b -> b.get("trayJobId").asText().equals(limited)).findFirst().orElseThrow();
    JsonNode second = w.bodies.stream().filter(b -> b.get("trayJobId").asText().equals(plain)).findFirst().orElseThrow();
    assertThat(first.get("memoryLimitMb").asInt()).isEqualTo(512);
    assertThat(second.has("memoryLimitMb")).as("no limit: none sent").isFalse();
    assertThat(first.has("keepLog")).as("no key: Tray keeps no logs, so none are streamed (CWDI-651)").isFalse();
    mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"kind\":\"trans\",\"source\":{\"type\":\"file\",\"path\":\"/etl/a.ktr\"},\"memoryLimitMb\":-1}"))
        .andExpect(status().isBadRequest());
  }

  /** CWDI-444: a run the worker's memory guard stopped fails the job with memory_guard and the guard's words. */
  @Test
  void aRunTheMemoryGuardStoppedFailsWithItsCode() throws Exception {
    worker("w1", 0);
    String id = submit("\"memoryLimitMb\":1");
    dispatcher.dispatchOnce();
    beatRuns("w1", 0, run("carte-1", id, "Finished (with errors)", "2026-12-08T10:00:07Z").replace("}",
        ",\"error\":\"The run was stopped: it held about 3 MB, over its memory limit of 1 MB.\",\"errorCode\":\"memory_guard\"}"));
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("errorCode").asText()).isEqualTo("memory_guard");
    assertThat(j.get("error").asText()).isEqualTo("The run was stopped: it held about 3 MB, over its memory limit of 1 MB.");
    assertThat(j.get("attempts").asInt()).isEqualTo(1);

    // CWDI-450: a run without a limit stopped for holding more than its share has a code of its own.
    String shared = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 0, run("carte-1", shared, "Finished (with errors)", "2026-12-08T10:00:08Z").replace("}",
        ",\"error\":\"The run was stopped: the worker was nearly out of memory\",\"errorCode\":\"memory_share\"}"));
    assertThat(job(shared).get("state").asText()).isEqualTo("FAILED");
    assertThat(job(shared).get("errorCode").asText()).isEqualTo("memory_share");

    // Any other code from a worker isn't taken: an ordinary failure has no code for a job that isn't a server run.
    String other = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 0, run("carte-1", other, "Finished (with errors)", "2026-12-08T10:00:09Z").replace("}",
        ",\"error\":\"Table output: duplicate key\",\"errorCode\":\"admin_said_so\"}"));
    assertThat(job(other).get("state").asText()).isEqualTo("FAILED");
    assertThat(job(other).has("errorCode")).isFalse();
  }

  @Test
  void aRefusingWorkerIsSkippedAndTheJobGoesElsewhere() throws Exception {
    StubCarte first = worker("a-first", 0);
    StubCarte second = worker("b-second", 1);
    first.status = 404;
    first.answer = "{\"error\":\"not_found\",\"message\":\"no file /etl/load_dw.ktr on this worker\"}";
    String id = submit(null);

    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("attempts").asInt()).as("a refusal is not an attempt").isZero();
    assertThat(j.get("error").asText()).isEqualTo("a-first: no file /etl/load_dw.ktr on this worker");

    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(first.bodies).hasSize(1);
    assertThat(second.bodies).hasSize(1);
    j = job(id);
    assertThat(j.get("workerId").asText()).isEqualTo("b-second");
    assertThat(j.get("error").isNull()).isTrue();
  }

  @Test
  void whenEveryMatchingWorkerRefusesTheJobWaitsAndTheWorkerIsAskedAgainAfterAPause() throws Exception {
    StubCarte old = worker("old-plugin", 0);
    old.status = 404;
    old.answer = "<html>Not found</html>";
    String id = submit(null);
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).as("CWDI-328: never failed for want of a worker").isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("workers_refused");
    assertThat(j.get("placement").asText()).contains("older than CWDI-189").contains("asked again 2 minutes after it");
    assertThat(old.bodies).as("not asked again before the pause").hasSize(1);

    // the worker is updated meanwhile
    old.status = 200;
    old.answer = "{\"carteId\":\"carte-1\",\"name\":\"load_dw\"}";
    clock.advance(Duration.ofMinutes(1));
    dispatcher.dispatchOnce();
    assertThat(old.bodies).hasSize(1);
    clock.advance(Duration.ofMinutes(1));
    beatRuns("old-plugin", 0, "");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(old.bodies).hasSize(2);
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(j.has("waitingCode")).as("only while queued").isFalse();
  }

  @Test
  void withNoWorkerTheJobWaitsForOne() throws Exception {
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("no_worker");

    worker("late", 0);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
  }

  @Test
  void aJobNoConnectedWorkerHasTheLabelsForWaits() throws Exception {
    worker("w1", 0);
    String id = submit("\"requiredLabels\":{\"region\":\"us\"}");
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("waitingCode").asText()).isEqualTo("no_matching_worker");
    assertThat(j.get("placement").asText()).contains("lacks label region=us");
  }

  @Test
  void anInvalidJobFailsAtOnce() throws Exception {
    StubCarte w = worker("w1", 0);
    w.status = 400;
    w.answer = "{\"error\":\"invalid_request\",\"message\":\"parameters has an invalid name\"}";
    String id = submit(null);
    dispatcher.dispatchOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("error").asText()).contains("parameters has an invalid name");
    assertThat(j.get("attempts").asInt()).isEqualTo(1);
  }

  @Test
  void anUnreachableWorkerIsSkipped() throws Exception {
    // The stub first: started after the port is closed, it could be given that same port (seen on CI).
    StubCarte up = worker("up", 2);
    int closed;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closed = s.getLocalPort();
    }
    register(registration("gone", "gone", "http://127.0.0.1:" + closed, "{}")).andExpect(status().isOk());
    seqs.put("gone", 0L);
    beatRuns("gone", 0, "");
    String id = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(id).get("error").asText()).startsWith("gone: the worker can't be reached");
    dispatcher.dispatchOnce();
    assertThat(job(id).get("workerId").asText()).isEqualTo("up");
    assertThat(up.bodies).hasSize(1);
  }

  @Test
  void withoutAnAnswerTheJobWaitsForTheHeartbeatInsteadOfRunningTwice() throws Exception {
    StubCarte slow = worker("slow", 0);
    worker("other", 3);
    slow.delayMs = 2_000;
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(j.get("carteId").isNull()).isTrue();
    assertThat(dispatcher.dispatchOnce()).as("not sent again").isZero();

    beatRuns("slow", 1, run("carte-late", id, "Running", null));
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("RUNNING");
    assertThat(j.get("carteId").asText()).isEqualTo("carte-late");
  }

  @Test
  void aJobNoWorkerCanTakeWaitsAndSaysWhy() throws Exception {
    worker("w1", 4);
    String id = submit("\"requiredLabels\":{\"region\":\"eu\"}");
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("placement").asText()).isEqualTo("waiting: no eligible worker: w1 no free slot");
    assertThat(j.get("waitingCode").asText()).isEqualTo("all_busy");
  }

  @Test
  void aCancelledJobIsNeverSent() throws Exception {
    StubCarte w = worker("w1", 0);
    String id = submit(null);
    mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk());
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(w.bodies).isEmpty();
    adminGet("/api/v1/jobs/{id}", id).andExpect(jsonPath("$.state").value("CANCELLED"));
  }

  // ---- CWDI-190: lost workers, timeouts, retries, cancelling running jobs.

  private JsonNode attempts(String id) throws Exception {
    String body = body(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/v1/jobs/{id}/attempts", id).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk()));
    ContractValidator.assertMatchesResponse("/jobs/{jobId}/attempts", "get", 200, body);
    return JSON.readTree(body).get("attempts");
  }

  /** Lets {@code gone} miss its heartbeats while the others keep beating, then runs the reaper. */
  private void silence(String gone, Duration d, String... alive) throws Exception {
    clock.advance(d);
    for (String w : alive) {
      beatRuns(w, 0, "");
    }
    reaper.run();
  }

  @Test
  void aJobWhoseWorkerGoesOfflineIsLostWhenItHasNoAttemptsLeft() throws Exception {
    worker("w1", 0);
    worker("w2", 3);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));

    silence("w1", Duration.ofSeconds(46), "w2");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("STALE"));
    assertThat(supervisor.superviseOnce()).as("a STALE worker usually comes back: not lost yet").isZero();
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");

    silence("w1", Duration.ofSeconds(15), "w2");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("OFFLINE"));
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 1 lost: worker w1 went OFFLINE while it held the job");
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_gone");
    JsonNode a = attempts(id);
    assertThat(a).hasSize(1);
    assertThat(a.get(0).get("outcome").asText()).isEqualTo("LOST");
    assertThat(a.get(0).get("workerId").asText()).isEqualTo("w1");
    assertThat(a.get(0).get("carteId").asText()).isEqualTo("carte-1");
    assertThat(a.get(0).get("counted").asBoolean()).isTrue();
    assertThat(failStreak("w1")).as("a lost run counts toward resting its worker (CWDI-335)").isEqualTo(1);
  }

  /** Loses w1's run of a 2-attempt job: w1 goes OFFLINE while it runs carte-1 and the job goes back in the queue. */
  private String loseRunOnW1(String... alive) throws Exception {
    String id = submit("\"maxAttempts\":2");
    dispatcher.dispatchOnce();
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    silence("w1", Duration.ofSeconds(46), alive);
    silence("w1", Duration.ofSeconds(15), alive);
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    return id;
  }

  /** w1 comes back from a cut longer than its lease: the same process registers again ("Tray no longer knows"). */
  private void w1ComesBack() throws Exception {
    register(registration("w1", "w1", cartes.get("w1").url(), "{\"region\":\"eu\"}")).andExpect(status().isOk());
  }

  /** CWDI-434: the stress test's case. The run ended while w1 was cut off; Tray must not run the job again. */
  @Test
  void aReturningWorkersRunThatEndedMeanwhileEndsTheJobInsteadOfRunningItAgain() throws Exception {
    StubCarte w1 = worker("w1", 0);
    String id = loseRunOnW1();
    assertThat(dispatcher.dispatchOnce()).as("no other worker").isZero();

    w1ComesBack();
    assertThat(dispatcher.dispatchOnce()).as("waits for w1's first heartbeat, which reports its runs").isZero();
    assertThat(w1.bodies).hasSize(1);

    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:01:20Z"));
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FINISHED");
    assertThat(j.get("workerId").asText()).isEqualTo("w1");
    assertThat(j.get("carteId").asText()).isEqualTo("carte-1");
    assertThat(j.get("attempts").asInt()).isEqualTo(1);
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(w1.bodies).as("the pipeline ran once").hasSize(1);
    JsonNode a = attempts(id);
    assertThat(a).hasSize(2);
    assertThat(a.get(0).get("outcome").asText()).isEqualTo("LOST");
    assertThat(a.get(0).get("counted").asBoolean()).isFalse();
    assertThat(a.get(0).get("error").asText()).endsWith("so Tray followed it again");
    assertThat(a.get(1).get("outcome").asText()).isEqualTo("FINISHED");
    assertThat(a.get(1).get("attempt").asInt()).isEqualTo(1);
  }

  @Test
  void aReturningWorkersRunStillGoingIsFollowedAgain() throws Exception {
    StubCarte w1 = worker("w1", 0);
    String id = loseRunOnW1();
    w1ComesBack();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");
    assertThat(dispatcher.dispatchOnce()).isZero();
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:01:20Z"));
    assertThat(job(id).get("state").asText()).isEqualTo("FINISHED");
    assertThat(w1.bodies).hasSize(1);
  }

  @Test
  void aReturningWorkerWithoutTheRunLetsTheJobGoAgain() throws Exception {
    StubCarte w1 = worker("w1", 0);
    String id = loseRunOnW1();
    w1ComesBack();
    beatRuns("w1", 0, "");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(w1.bodies).hasSize(2);
    assertThat(job(id).get("attempts").asInt()).isEqualTo(2);
  }

  /** CWDI-434: the job already went to another worker; the returning worker's copy is stopped, not run to the end. */
  @Test
  void whenTheJobWasSentAgainTheReturningWorkersRunIsStopped() throws Exception {
    StubCarte w1 = worker("w1", 0);
    StubCarte w2 = worker("w2", 3);
    String id = loseRunOnW1("w2");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("workerId").asText()).isEqualTo("w2");

    w1ComesBack();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    assertThat(job(id).get("workerId").asText()).as("the job stays with attempt 2").isEqualTo("w2");
    supervisor.superviseOnce();
    assertThat(w1.trayStops.size() + w1.stops.size()).as("w1 was asked to stop its copy").isEqualTo(1);
    assertThat(w2.trayStops.size() + w2.stops.size()).isZero();
    assertThat(attempts(id).get(0).get("error").asText()).endsWith("so Tray stopped it");
    supervisor.superviseOnce();
    assertThat(w1.trayStops.size() + w1.stops.size()).as("asked once").isEqualTo(1);
  }

  @Test
  void whenTheJobWasSentAgainARunThatEndedMeanwhileIsOnRecord() throws Exception {
    worker("w1", 0);
    worker("w2", 3);
    String id = loseRunOnW1("w2");
    dispatcher.dispatchOnce();
    w1ComesBack();
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:01:20Z"));
    JsonNode j = job(id);
    assertThat(j.get("workerId").asText()).isEqualTo("w2");
    assertThat(j.get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(attempts(id).get(0).get("error").asText())
        .endsWith("this run had ended FINISHED at 2026-12-08T10:01:20Z, so the pipeline may have run twice");
  }

  /**
   * CWDI-433: Tray is down longer than a lease while a worker runs a job, and the job ends meanwhile. The worker keeps
   * it and reports it when Tray is back; a restarted Tray must not judge the worker on the silence of its own outage.
   */
  @Test
  void aRunThatEndsWhileTrayIsDownIsReportedNotLost() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));

    // Tray is down for 70 s (more than the 60 s lease), then a new Tray process starts on the same database
    clock.advance(Duration.ofSeconds(70));
    io.github.rmansoor.tray.registry.Reaper restarted =
        new io.github.rmansoor.tray.registry.Reaper(workerRepo, props, clock, runService, eventBuffer);
    assertThat(restarted.run()).as("no worker is judged on the outage").isZero();
    assertThat(supervisor.superviseOnce()).isZero();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"));

    // the worker's backed-off heartbeat arrives 30 s after the restart, reporting the run it finished meanwhile
    clock.advance(Duration.ofSeconds(30));
    assertThat(restarted.run()).isZero();
    assertThat(supervisor.superviseOnce()).isZero();
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:40Z"));
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FINISHED");
    assertThat(j.get("error").isNull()).isTrue();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"));
  }

  /** CWDI-433: a job sent just before Tray went down is waited for after the restart, not lost as unreported. */
  @Test
  void aJobSentJustBeforeTrayWentDownIsWaitedForAfterTheRestart() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    clock.advance(props.dispatch().ackTimeout().plusSeconds(30));
    io.github.rmansoor.tray.jobs.JobSupervisor restarted = new io.github.rmansoor.tray.jobs.JobSupervisor(jobRepo, workerRepo,
        carteClient, props, clock, txTemplate, eventBuffer, workerRest, strayRuns);
    new io.github.rmansoor.tray.registry.Reaper(workerRepo, props, clock, runService, eventBuffer).run();
    assertThat(restarted.superviseOnce()).as("the worker couldn't report it while Tray was down").isZero();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");
  }

  /** CWDI-433: the grace after a restart is one lease; a worker that never comes back is still given up on. */
  @Test
  void aWorkerThatDoesntComeBackAfterARestartGoesOfflineOneLeaseLater() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    clock.advance(Duration.ofSeconds(70));
    io.github.rmansoor.tray.registry.Reaper restarted =
        new io.github.rmansoor.tray.registry.Reaper(workerRepo, props, clock, runService, eventBuffer);

    clock.advance(Duration.ofSeconds(45));
    restarted.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("STALE"));
    assertThat(supervisor.superviseOnce()).isZero();

    clock.advance(Duration.ofSeconds(15));
    restarted.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("OFFLINE"));
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    assertThat(job(id).get("state").asText()).isEqualTo("LOST");
  }

  private int failStreak(String workerId) {
    return jdbc.sql("SELECT fail_streak FROM tray_worker_rest WHERE worker_id = ?").param(workerId)
        .query(Integer.class).optional().orElse(0);
  }

  @Test
  void aLostJobWithAttemptsLeftRunsAgainElsewhereUntilTheyRunOut() throws Exception {
    worker("w1", 0);
    worker("w2", 1);
    worker("w3", 2);
    String id = submit("\"maxAttempts\":2");
    dispatcher.dispatchOnce();
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");

    silence("w1", Duration.ofSeconds(61), "w2", "w3");
    supervisor.superviseOnce();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("attempts").asInt()).isEqualTo(1);
    assertThat(j.get("workerId").isNull()).isTrue();

    dispatcher.dispatchOnce();
    j = job(id);
    assertThat(j.get("workerId").asText()).isEqualTo("w2");
    assertThat(j.get("attempts").asInt()).isEqualTo(2);

    silence("w2", Duration.ofSeconds(61), "w3");
    supervisor.superviseOnce();
    j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("error").asText()).startsWith("attempt 2 of 2 lost: worker w2 went OFFLINE");
    assertThat(attempts(id)).extracting(n -> n.get("workerId").asText() + ":" + n.get("outcome").asText())
        .containsExactly("w1:LOST", "w2:LOST");
  }

  @Test
  void aJobItsWorkerNeverReportsIsLostAfterTheAckTimeout() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    silence("w1", Duration.ofSeconds(119), "w1");
    assertThat(supervisor.superviseOnce()).isZero();
    silence("w1", Duration.ofSeconds(1), "w1");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 1 lost: worker w1 didn't report the run within 2m");
    assertThat(j.get("errorCode").asText()).isEqualTo("not_reported");
    assertThat(failStreak("w1")).isEqualTo(1);
  }

  @Test
  void aRunPastItsTimeoutIsStoppedOnCarteAndFails() throws Exception {
    StubCarte w = worker("w1", 0);
    String id = submit("\"timeoutSeconds\":60");
    dispatcher.dispatchOnce();
    clock.advance(Duration.ofSeconds(5));
    beatRuns("w1", 1, run("carte-1", id, "Running", null).replace("2026-12-08T10:00:01Z", "2026-12-08T10:00:05Z"));

    silence("w1", Duration.ofSeconds(59), "w1");
    assertThat(supervisor.superviseOnce()).isZero();
    silence("w1", Duration.ofSeconds(1), "w1");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);

    assertThat(w.stops).containsExactly("/kettle/stopTrans/?xml=Y&name=load_dw&id=carte-1");
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("error").asText()).isEqualTo("timed out after 1m; Carte stopped the run");
    assertThat(attempts(id).get(0).get("outcome").asText()).isEqualTo("TIMED_OUT");

    // Carte's report of the stopped run arrives later and changes nothing.
    beatRuns("w1", 0, run("carte-1", id, "Stopped", "2026-12-08T10:01:06Z"));
    assertThat(job(id).get("error").asText()).isEqualTo("timed out after 1m; Carte stopped the run");
  }

  @Test
  void cancellingARunningJobStopsItOnCarte() throws Exception {
    StubCarte w = worker("w1", 0);
    w.answer = "{\"carteId\":\"carte-9\",\"name\":\"nightly job\"}";
    String id = submit(null).toString();
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-9", id, "Running", null));

    mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CANCELLED"))
        .andExpect(jsonPath("$.error").value("cancelled by submitter"));
    assertThat(w.stops).containsExactly("/kettle/stopTrans/?xml=Y&name=nightly+job&id=carte-9");
    assertThat(attempts(id).get(0).get("outcome").asText()).isEqualTo("CANCELLED");

    beatRuns("w1", 0, run("carte-9", id, "Stopped", "2026-12-08T10:00:20Z"));
    assertThat(job(id).get("state").asText()).isEqualTo("CANCELLED");
    // Cancelling again is fine: the job stays cancelled, and Carte isn't asked a second time.
    mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CANCELLED"));
    assertThat(w.stops).hasSize(1);
  }

  @Test
  void everyDispatchIsInTheAttemptHistory() throws Exception {
    StubCarte refuses = worker("a", 0);
    worker("b", 1);
    refuses.status = 500;
    refuses.answer = "{\"error\":\"start_failed\",\"message\":\"disk full\"}";
    String id = submit(null);
    dispatcher.dispatchOnce();
    dispatcher.dispatchOnce();
    beatRuns("b", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));

    JsonNode a = attempts(id);
    assertThat(a).hasSize(2);
    assertThat(a.get(0).get("outcome").asText()).isEqualTo("REFUSED");
    assertThat(a.get(0).get("counted").asBoolean()).isFalse();
    assertThat(a.get(0).get("workerId").asText()).isEqualTo("a");
    assertThat(a.get(0).get("error").asText()).contains("disk full");
    assertThat(a.get(1).get("outcome").asText()).isEqualTo("FINISHED");
    assertThat(a.get(1).get("workerId").asText()).isEqualTo("b");
    assertThat(a.get(1).get("attempt").asInt()).isEqualTo(1);
    assertThat(job(id).get("attempts").asInt()).isEqualTo(1);
  }

  // ---- CWDI-387: a pipeline the worker read and can't start fails at once.

  @Test
  void aPipelineTheWorkerCantStartFailsAtOnceAndTheWorkerIsntRested() throws Exception {
    StubCarte cant = worker("a", 0);
    StubCarte other = worker("b", 1);
    cant.status = 422;
    cant.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_missing_plugin\","
        + "\"message\":\"step 'Fancy' has no plugin here\"}";
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isZero();
    dispatcher.dispatchOnce();

    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("error").asText()).contains("has no plugin here");
    JsonNode a = attempts(id);
    assertThat(a).hasSize(1);
    assertThat(a.get(0).get("outcome").asText()).isEqualTo("REJECTED");
    assertThat(other.bodies).as("no other worker is tried").isEmpty();
    assertThat(failStreak("a")).as("not the worker's fault").isZero();
  }

  @Test
  void aReasonTrayDoesntKnowStillFailsPlainly() throws Exception {
    StubCarte cant = worker("a", 0);
    cant.status = 422;
    cant.answer = "{\"error\":\"cannot_start\",\"reason\":\"start_some_day\",\"message\":\"no\"}";
    String id = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(id).get("state").asText()).isEqualTo("FAILED");
    assertThat(job(id).get("error").asText()).isEqualTo("the worker can't start the run: no");
  }

  @Test
  void aWorkerFaultWhileStartingStillGoesBackInTheQueue() throws Exception {
    StubCarte broke = worker("a", 0);
    broke.status = 500;
    broke.answer = "{\"error\":\"start_failed\",\"message\":\"no temp folder\"}";
    String id = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(id).get("state").asText()).isEqualTo("QUEUED");
    assertThat(job(id).get("waitingCode").asText()).isEqualTo("workers_refused");
    assertThat(failStreak("a")).isEqualTo(1);
  }

  // ---- CWDI-445: a worker whose memory is high refuses new runs for a while.

  private static void memoryHigh(StubCarte c, int retryAfterSeconds) {
    c.status = 503;
    c.answer = "{\"error\":\"memory_high\",\"message\":\"this worker's memory is 91% full after garbage collection\","
        + "\"retryAfterSeconds\":" + retryAfterSeconds + "}";
  }

  @Test
  void aWorkerWithHighMemoryIsLeftAloneForAWhileAndTheJobGoesElsewhere() throws Exception {
    StubCarte full = worker("full", 0);
    StubCarte roomy = worker("roomy", 1);
    memoryHigh(full, 20);
    String first = submit(null);

    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(first);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("attempts").asInt()).as("not an attempt").isZero();
    assertThat(failStreak("full")).as("nothing is wrong with the worker").isZero();

    // The next pass, and a second job, go to the other worker: the full one isn't asked while its pause lasts.
    String second = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(2);
    assertThat(full.bodies).as("asked once").hasSize(1);
    assertThat(roomy.bodies).hasSize(2);
    assertThat(job(second).get("workerId").asText()).isEqualTo("roomy");
  }

  @Test
  void withOnlyWorkersWithHighMemoryTheJobWaitsWithMemoryHighAndTriesAgainAfterThePause() throws Exception {
    StubCarte full = worker("full-alone", 0); // its own id: the dispatcher remembers pauses across tests
    memoryHigh(full, 20);
    String id = submit(null);

    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("memory_high");
    assertThat(full.bodies).as("not asked again during the pause").hasSize(1);

    up(full);
    clock.advance(Duration.ofSeconds(21));
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");
  }

  // ---- CWDI-181: a worker that refuses a job because it is shutting down. Its own drain never reached Tray here.

  private static void shuttingDown(StubCarte c) {
    c.status = 503;
    c.answer = "{\"error\":\"shutting_down\",\"message\":\"this worker is shutting down\"}";
  }

  private static void up(StubCarte c) {
    c.status = 200;
    c.answer = "{\"carteId\":\"carte-1\",\"name\":\"load_dw\"}";
  }

  @Test
  void theNextPassSendsTheJobToAnotherWorkerAndTheOneLeavingIsMarked() throws Exception {
    StubCarte leaving = worker("leaving", 0);
    StubCarte other = worker("other", 3);
    shuttingDown(leaving);
    String id = submit(null);

    assertThat(dispatcher.dispatchOnce()).isZero();
    var w = adminGet("/api/v1/workers/{id}", "leaving").andExpect(jsonPath("$.state").value("DRAINING"))
        .andExpect(jsonPath("$.shuttingDown").value(true))
        .andExpect(jsonPath("$.events[0].reason").value("shutting down: it refused a job, so Tray drained it"))
        .andExpect(jsonPath("$.events[0].actor").value("tray"));
    ContractValidator.assertMatches("WorkerDetail", body(w));

    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(leaving.bodies).as("asked once").hasSize(1);
    assertThat(other.bodies).hasSize(1);
    assertThat(job(id).get("workerId").asText()).isEqualTo("other");
  }

  @Test
  void withOnlyThatWorkerTheJobWaitsAndRunsOnceItRegistersAgain() throws Exception {
    StubCarte only = worker("w1", 0);
    shuttingDown(only);
    String id = submit(null);
    for (int pass = 0; pass < 3; pass++) {
      assertThat(dispatcher.dispatchOnce()).isZero();
    }
    assertThat(only.bodies).as("asked once").hasSize(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("attempts").asInt()).isZero();
    adminGet("/api/v1/jobs/{id}/attempts", id).andExpect(jsonPath("$.attempts.length()").value(1))
        .andExpect(jsonPath("$.attempts[0].outcome").value("REFUSED"))
        .andExpect(jsonPath("$.attempts[0].counted").value(false));

    up(only);
    register(registration("w1", "w1", only.url(), "{\"region\":\"eu\"}")).andExpect(status().isOk())
        .andExpect(jsonPath("$.workerState").value("ONLINE"));
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");
  }

  @Test
  void aWorkerThatRegisteredAgainBeforeItsAnswerArrivedStaysOnline() throws Exception {
    StubCarte w = worker("w1", 0);
    shuttingDown(w);
    w.whileAnswering = () -> {
      clock.advance(Duration.ofSeconds(1));
      register(registration("w1", "w1", w.url(), "{\"region\":\"eu\"}")).andExpect(status().isOk());
    };
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(w.failure).isNull();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"))
        .andExpect(jsonPath("$.shuttingDown").doesNotExist())
        .andExpect(jsonPath("$.events[0].reason").value("re-registered"));

    w.whileAnswering = null;
    up(w);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");
  }

  // ---- CWDI-340: a worker killed during a run and back before it counts as offline.

  private void registerAgain(String id, StubCarte c, String startedAt) throws Exception {
    register(registration(id, id, c.url(), "{\"region\":\"eu\"}").replace("2026-12-08T09:59:50Z", startedAt))
        .andExpect(status().isOk());
  }

  private static final String RESTARTED = "The worker restarted (its new process started at 2026-12-08T10:00:18Z) "
      + "before it reported how this run ended.";

  /** Dispatches the job to w1, reports it running, and brings w1 back as a new process within its lease. */
  private StubCarte restartDuring(String id) throws Exception {
    StubCarte w = cartes.get("w1");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");
    clock.advance(Duration.ofSeconds(20)); // never STALE or OFFLINE
    registerAgain("w1", w, "2026-12-08T10:00:18Z");
    beatRuns("w1", 0, "");
    return w;
  }

  @Test
  void aJobItsRestartedWorkerNoLongerKnowsIsLost() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    StubCarte w = restartDuring(id);

    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 1 lost: " + RESTARTED);
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_restarted");
    ContractValidator.assertMatches("Job", j.toString());
    adminGet("/api/v1/jobs/{id}/attempts", id).andExpect(jsonPath("$.attempts.length()").value(1))
        .andExpect(jsonPath("$.attempts[0].outcome").value("LOST"))
        .andExpect(jsonPath("$.attempts[0].error").value(RESTARTED));
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[0].state").value("lost"));
    assertThat(supervisor.superviseOnce()).isZero();
    assertThat(dispatcher.dispatchOnce()).as("not sent again by itself").isZero();
    assertThat(w.bodies).hasSize(1);

    // A late report of the old run changes nothing for the job, nor the worker's count.
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));
    assertThat(job(id).get("state").asText()).isEqualTo("LOST");
    assertThat(failStreak("w1")).as("the restart counts once (CWDI-335)").isEqualTo(1);
  }

  @Test
  void aJobWithAttemptsLeftIsQueuedAgainWhenItsWorkerRestarts() throws Exception {
    worker("w1", 0);
    String id = submit("\"maxAttempts\":2");
    StubCarte w = restartDuring(id);

    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 2 lost: " + RESTARTED);
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_restarted");
    w.answer = w.answer.replace("carte-1", "carte-2");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(w.bodies).hasSize(2);
    assertThat(job(id).has("errorCode")).as("the new attempt has no error").isFalse();
    beatRuns("w1", 1, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z")); // the first attempt's run
    assertThat(job(id).get("state").asText()).as("only its own run moves the second attempt").isEqualTo("DISPATCHED");
    beatRuns("w1", 1, run("carte-2", id, "Running", null));
    registerAgain("w1", w, "2026-12-08T10:00:19Z");

    assertThat(job(id).get("state").asText()).as("no attempts left").isEqualTo("LOST");
    adminGet("/api/v1/jobs/{id}/attempts", id).andExpect(jsonPath("$.attempts.length()").value(2))
        .andExpect(jsonPath("$.attempts[0].attempt").value(1)).andExpect(jsonPath("$.attempts[0].carteId").value("carte-1"))
        .andExpect(jsonPath("$.attempts[0].outcome").value("LOST")).andExpect(jsonPath("$.attempts[0].error").value(RESTARTED))
        .andExpect(jsonPath("$.attempts[0].errorCode").value("worker_restarted"))
        .andExpect(jsonPath("$.attempts[1].attempt").value(2)).andExpect(jsonPath("$.attempts[1].carteId").value("carte-2"));
  }

  @Test
  void aWorkerThatRegistersAgainFromTheSameProcessKeepsItsJob() throws Exception {
    StubCarte w = worker("w1", 0);
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    beatRuns("w1", 1, run("carte-1", id, "Running", null));

    registerAgain("w1", w, "2026-12-08T09:59:50Z");
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");
    beatRuns("w1", 0, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));
    assertThat(job(id).get("state").asText()).isEqualTo("FINISHED");
  }

  @Test
  void aJobTheNewProcessMayHaveReceivedIsNotLostByItsRegistration() throws Exception {
    StubCarte w = worker("w1", 0);
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);

    registerAgain("w1", w, "2026-12-08T09:59:58Z"); // started before Tray sent the job, registered after
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    assertThat(job(id).get("state").asText()).isEqualTo("RUNNING");
  }

  // ---- CWDI-217: workers whose plugin checks Tray's signature.

  @Test
  void afterARestartTrayWaitsForTheWorkersNextHeartbeat() throws Exception {
    StubCarte w = signingWorker("w1");
    String running = submit("\"timeoutSeconds\":60");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    beatRuns("w1", 1, run("carte-1", running, "Running", null));
    String queued = submit(null);
    int calls = w.signed.size();

    // What Tray signs with is in its memory only.
    ((Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(workerSecrets, "signing")).clear();
    assertThat(dispatcher.dispatchOnce()).isZero();
    assertThat(job(queued).get("state").asText()).isEqualTo("QUEUED");
    assertThat(job(queued).get("placement").asText()).startsWith("waiting: w1: Tray can't sign calls");
    mvc.perform(post("/api/v1/jobs/{id}/cancel", running).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("try_again"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Retry-After", "15"));
    assertThat(job(running).get("state").asText()).as("not cancelled while its run goes on").isEqualTo("RUNNING");
    clock.set(java.time.Instant.parse("2026-12-08T10:01:30Z"));
    supervisor.superviseOnce();
    assertThat(job(running).get("state").asText()).as("the timeout waits too").isEqualTo("RUNNING");
    assertThat(w.signed).hasSize(calls);
    assertThat(w.auth.stream().filter(java.util.Objects::nonNull)).as("never the shared login instead").isEmpty();

    beatRuns("w1", 1, run("carte-1", running, "Running", null));
    supervisor.superviseOnce();
    assertThat(job(running).get("state").asText()).isEqualTo("FAILED");
    assertThat(w.trayStops).hasSize(1);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(queued).get("attempts").asInt()).isEqualTo(1);
  }

  /** A worker that advertises signed-dispatch, so Tray signs its calls with the worker's secret. */
  private StubCarte signingWorker(String id) throws Exception {
    StubCarte c = new StubCarte();
    cartes.put(id, c);
    register(registration(id, id, c.url(), "{\"region\":\"eu\"}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\"],\"startedAt\":")).andExpect(status().isOk());
    beatRuns(id, 0, "");
    return c;
  }

  /** Checks a signature the way the worker's plugin does (TraySignature), from the worker's own secret. */
  private static boolean goodSignature(String header, String secret, String path, String body, long now) throws Exception {
    java.util.regex.Matcher m = java.util.regex.Pattern
        .compile("^v1 t=(\\d+),n=([A-Za-z0-9_-]{16,64}),s=([A-Za-z0-9_-]{43})$").matcher(header == null ? "" : header);
    if (!m.matches() || Math.abs(now - Long.parseLong(m.group(1))) > 60) {
      return false;
    }
    var sha = java.security.MessageDigest.getInstance("SHA-256");
    String secretHash = java.util.HexFormat.of().formatHex(sha.digest(secret.getBytes(StandardCharsets.UTF_8)));
    var mac = javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(new javax.crypto.spec.SecretKeySpec(secretHash.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
    byte[] key = mac.doFinal("tray-dispatch-v1".getBytes(StandardCharsets.US_ASCII));
    mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
    String payload = "v1\nPOST\n" + path + "\n" + m.group(1) + "\n" + m.group(2) + "\n"
        + java.util.HexFormat.of().formatHex(sha.digest(body.getBytes(StandardCharsets.UTF_8)));
    String expected = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    return expected.equals(m.group(3));
  }

  @Test
  void aWorkerThatChecksSignaturesGetsTraysSignatureOnEveryCall() throws Exception {
    StubCarte w = signingWorker("w1");
    String id = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");

    String[] call = w.signed.get(0);
    long now = clock.instant().getEpochSecond();
    assertThat(call[1]).isEqualTo("/kettle/trayRun/");
    assertThat(goodSignature(call[0], secrets.get("w1"), "/kettle/trayRun/", call[2], now)).isTrue();
    assertThat(goodSignature(call[0], "some-other-workers-secret", "/kettle/trayRun/", call[2], now)).isFalse();

    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.capabilities[0]").value("signed-dispatch"));
  }

  @Test
  void cancellingOnASigningWorkerStopsTheRunThroughTrayStop() throws Exception {
    StubCarte w = signingWorker("w1");
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));

    mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CANCELLED"));
    assertThat(w.stops).as("no stopTrans with the shared login").isEmpty();
    assertThat(w.trayStops).hasSize(1);
    assertThat(w.trayStops.get(0).get("kind").asText()).isEqualTo("trans");
    assertThat(w.trayStops.get(0).get("carteId").asText()).isEqualTo("carte-1");
    String[] call = w.signed.get(1);
    assertThat(goodSignature(call[0], secrets.get("w1"), "/kettle/trayStop/", call[2], clock.instant().getEpochSecond()))
        .isTrue();
  }

  @Test
  void aWorkerOnAnOlderPluginIsStillCalledWithTheSharedLoginAndNoSignature() throws Exception {
    StubCarte w = worker("w1", 0);
    submit(null);
    dispatcher.dispatchOnce();
    assertThat(w.signed.get(0)[0]).isNull();
    assertThat(w.auth.get(0)).startsWith("Basic ");
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.capabilities").isEmpty());
  }

  // ---- CWDI-341: a slot is busy from the dispatch until the worker reports the run's end.

  @Test
  void aJobTheWorkerHasNotReportedYetHoldsItsSlotThoughALaterHeartbeatShowsItFree() throws Exception {
    worker("w1", 3); // one slot of four free
    String first = submit(null);
    String second = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(first).get("state").asText()).isEqualTo("DISPATCHED");

    // The worker took its figures before the job arrived: nothing new is busy, and the run isn't in it.
    clock.advance(Duration.ofSeconds(1));
    beatRuns("w1", 3, "");
    assertThat(dispatcher.dispatchOnce()).as("the slot still belongs to the first job").isZero();
    assertThat(job(second).get("state").asText()).isEqualTo("QUEUED");

    beatRuns("w1", 4, run("carte-1", first, "Running", null));
    assertThat(dispatcher.dispatchOnce()).isZero();

    beatRuns("w1", 3, run("carte-1", first, "Finished", "2026-12-08T10:00:09Z"));
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(second).get("state").asText()).isEqualTo("DISPATCHED");
  }

  @Test
  void aRunThatEndsBeforeAnyHeartbeatReportedItFreesItsSlotWithThatHeartbeat() throws Exception {
    StubCarte c = worker("w1", 3);
    String first = submit(null);
    String second = submit(null);
    dispatcher.dispatchOnce();
    assertThat(dispatcher.dispatchOnce()).isZero();

    // Dispatched, ran and ended between two heartbeats: the next one reports it ended, never running.
    clock.advance(Duration.ofSeconds(2));
    beatRuns("w1", 3, run("carte-1", first, "Finished (with errors)", "2026-12-08T10:00:01.250Z"));
    JsonNode j = job(first);
    assertThat(j.get("state").asText()).isEqualTo("FAILED");
    assertThat(j.get("endedAt").asText()).as("the worker's end, not the heartbeat's time")
        .isEqualTo("2026-12-08T10:00:01.250Z");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(second).get("workerId").asText()).isEqualTo("w1");
    assertThat(c.bodies).hasSize(2);
  }

  @Test
  void twoRunsEndingInTheSameMillisecondFreeTwoSlotsAndNoMore() throws Exception {
    StubCarte c = worker("w1", 2); // two slots of four free
    c.numbered = true;
    String a = submit(null);
    String b = submit(null);
    String next1 = submit(null);
    String next2 = submit(null);
    String last = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(2);
    beatRuns("w1", 4, run("carte-1", a, "Running", null) + "," + run("carte-2", b, "Running", null));
    assertThat(dispatcher.dispatchOnce()).isZero();

    String at = "2026-12-08T10:00:09.123Z";
    beatRuns("w1", 2, run("carte-1", a, "Finished", at) + "," + run("carte-2", b, "Finished", at));
    assertThat(job(a).get("endedAt").asText()).isEqualTo(at);
    assertThat(job(b).get("endedAt").asText()).isEqualTo(at);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(2);
    assertThat(job(next1).get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(job(next2).get("state").asText()).isEqualTo("DISPATCHED");
    assertThat(dispatcher.dispatchOnce()).as("never more runs than slots").isZero();
    assertThat(job(last).get("state").asText()).isEqualTo("QUEUED");
  }

  @Test
  void aStoredSnapshotWithoutSlotFiguresDoesNotBreakTheNextHeartbeat() throws Exception {
    worker("w1", 2);
    // A snapshot stored by an older Tray, or by status polling, can lack the figure.
    jdbc.sql("UPDATE tray_worker SET snapshot = REPLACE(snapshot, '\"slotsInUse\":2', '\"slotsInUse\":null') WHERE worker_id = 'w1'")
        .update();
    assertThat(jdbc.sql("SELECT snapshot FROM tray_worker WHERE worker_id = 'w1'").query(String.class).single())
        .contains("\"slotsInUse\":null");
    beatRuns("w1", 1, "");
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");
  }

  @Test
  void finishedRunsTeachTrayWhatToExpectOfThePipeline() throws Exception {
    StubCarte c = worker("w1", 0);
    c.numbered = true;
    for (int i = 1; i <= 3; i++) {
      String id = submit(null);
      dispatcher.dispatchOnce();
      beatRuns("w1", 1, run("carte-" + i, id, "Running", null));
      beatRuns("w1", 0, run("carte-" + i, id, "Finished", "2026-12-08T10:00:09Z"));
      assertThat(job(id).get("state").asText()).isEqualTo("FINISHED");
    }
    JsonNode expected = job(submit(null)).get("expected");
    assertThat(expected.get("durationMs").asLong()).isEqualTo(8_000);
    assertThat(expected.get("basedOnRuns").asInt()).isEqualTo(3);
    assertThat(expected.get("basis").asText()).isEqualTo("estimate");
    assertThat(expected.has("heapBytes")).isFalse(); // these heartbeats carry no processor time to measure with
  }

  // --- CWDI-335 ---

  @Test
  void aWorkerThatKeepsFailingRestsAndTheNextJobGoesElsewhere() throws Exception {
    StubCarte flaky = worker("flaky", 0);
    StubCarte steady = worker("steady", 2);
    flaky.status = 500;
    flaky.answer = "{\"error\":\"internal\",\"message\":\"OutOfMemoryError\"}";
    for (int i = 0; i < 3; i++) {
      String id = submit(null);
      assertThat(dispatcher.dispatchOnce()).as("flaky is idler, so it is asked first and fails").isZero();
      assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
      assertThat(job(id).get("workerId").asText()).isEqualTo("steady");
      clock.advance(Duration.ofSeconds(31)); // another incident
      beatRuns("flaky", 0, "");
      beatRuns("steady", 2, run("carte-1", id, "Finished", "2026-12-08T10:00:09Z"));
    }
    assertThat(flaky.bodies).hasSize(3);
    JsonNode w = JSON.readTree(body(adminGet("/api/v1/workers/{id}", "flaky").andExpect(status().isOk())));
    assertThat(w.at("/resting/failures").asInt()).isEqualTo(3);
    assertThat(w.at("/resting/lastFailure").asText()).contains("HTTP 500");

    String next = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(flaky.bodies).as("the resting worker isn't asked").hasSize(3);
    assertThat(job(next).get("workerId").asText()).isEqualTo("steady");

    mvc.perform(post("/api/v1/workers/{id}/clear-rest", "flaky").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk());
    flaky.status = 200;
    beatRuns("steady", 3, "");
    String after = submit(null);
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(after).get("workerId").asText()).isEqualTo("flaky");
  }

  @Test
  void aStepErrorIsThePipelinesFaultNotTheWorkers() throws Exception {
    worker("w1", 0);
    for (int i = 0; i < 3; i++) {
      String id = submit(null);
      dispatcher.dispatchOnce();
      beatRuns("w1", 0, run("carte-1", id, "Finished (with errors)", "2026-12-08T10:00:07Z").replace("}",
          ",\"error\":\"Table output: duplicate key\"}"));
      assertThat(job(id).get("state").asText()).isEqualTo("FAILED");
      clock.advance(Duration.ofSeconds(31));
    }
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_worker_rest WHERE fail_streak > 0 OR rest_until IS NOT NULL")
        .query(Integer.class).single()).isZero();
  }

  @Test
  void aJobGoesToTheWorkerWithItsPreferredLabels() throws Exception {
    StubCarte far = new StubCarte();
    StubCarte near = new StubCarte();
    cartes.put("far", far);
    cartes.put("near", near);
    register(registration("far", "far", far.url(), "{\"zone\":\"us-1\"}")).andExpect(status().isOk());
    register(registration("near", "near", near.url(), "{\"zone\":\"eu-1\"}")).andExpect(status().isOk());
    beatRuns("far", 0, "");
    beatRuns("near", 2, "");
    String id = submit("\"preferredLabels\":{\"zone\":\"eu-1\"}");
    JsonNode queued = job(id);
    assertThat(queued.at("/preferredLabels/zone").asText()).isEqualTo("eu-1");
    ContractValidator.assertMatches("Job", queued.toString());

    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    JsonNode j = job(id);
    assertThat(j.get("workerId").asText()).isEqualTo("near");
    assertThat(j.get("placement").asText()).contains("has 1 of 1 preferred labels (zone=eu-1)");
    assertThat(far.bodies).isEmpty();
  }

  // ---- CWDI-451: a worker that ran out of memory says so when it registers again.

  private static final String OOM_WORDS = "The worker ran out of memory and stopped; the run did not finish. Set a memory "
      + "limit or run it again. The job can be set to try again on another worker (maxAttempts).";

  /** w1 registers again from a new process, saying its last one ran out of memory at {@code at}. */
  private void comesBackFromOutOfMemory(String id, String startedAt, String at) throws Exception {
    register(registration(id, id, cartes.get(id).url(), "{\"region\":\"eu\"}")
        .replace("\"startedAt\":\"2026-12-08T09:59:50Z\"",
            "\"startedAt\":\"" + startedAt + "\",\"lastExit\":{\"reason\":\"out_of_memory\",\"at\":\"" + at + "\"}"))
        .andExpect(status().isOk());
  }

  @Test
  void aRunLostWhenItsWorkerRanOutOfMemorySaysSoOnceTheWorkerIsBack() throws Exception {
    worker("w1", 0);
    worker("w2", 4);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    silence("w1", Duration.ofSeconds(61), "w2");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    assertThat(job(id).get("errorCode").asText()).isEqualTo("worker_gone");

    // The worker ran out of memory at 10:00:20 and its supervisor started it again.
    comesBackFromOutOfMemory("w1", "2026-12-08T10:01:05Z", "2026-12-08T10:00:20Z");
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_out_of_memory");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 1 lost: " + OOM_WORDS);
    assertThat(j.get("attempts").asInt()).as("nothing is tried again").isEqualTo(1);
    JsonNode a = attempts(id);
    assertThat(a).hasSize(1);
    assertThat(a.get(0).get("errorCode").asText()).isEqualTo("worker_out_of_memory");
  }

  @Test
  void aWorkerThatRestartsAtOnceAfterRunningOutOfMemoryGivesTheRunsItHadTheCause() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run("carte-1", id, "Running", null));
    clock.advance(Duration.ofSeconds(8));
    // Tray never saw it go: the new process registers first, and the old one's runs are lost as it does.
    comesBackFromOutOfMemory("w1", "2026-12-08T10:00:07Z", "2026-12-08T10:00:05Z");
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_out_of_memory");
  }

  @Test
  void aRunLostLongBeforeTheWorkerRanOutOfMemoryKeepsItsOwnReason() throws Exception {
    worker("w1", 0);
    worker("w2", 4);
    String id = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run(job(id).get("carteId").asText(), id, "Running", null));
    silence("w1", Duration.ofSeconds(61), "w2");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    assertThat(job(id).get("errorCode").asText()).isEqualTo("worker_gone");

    // The same process ran on for an hour, then ran out of memory: that has nothing to do with the run lost before.
    clock.advance(Duration.ofHours(1));
    comesBackFromOutOfMemory("w1", "2026-12-08T11:01:00Z", "2026-12-08T11:00:50Z");
    assertThat(job(id).get("errorCode").asText()).isEqualTo("worker_gone");
    assertThat(attempts(id).get(0).get("errorCode").asText()).isEqualTo("worker_gone");
  }

  @Test
  void aRunTheWorkerNeverReportedBecauseItRanOutOfMemorySaysSo() throws Exception {
    worker("w1", 0);
    String id = submit(null);
    dispatcher.dispatchOnce();
    // The run filled the memory before the worker's first heartbeat; the worker's supervisor started it again at once.
    clock.advance(Duration.ofSeconds(5));
    comesBackFromOutOfMemory("w1", "2026-12-08T10:00:08Z", "2026-12-08T10:00:04Z");
    assertThat(job(id).get("state").asText()).isEqualTo("DISPATCHED");

    clock.advance(Duration.ofMinutes(2));
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("LOST");
    assertThat(j.get("errorCode").asText()).isEqualTo("worker_out_of_memory");
    assertThat(j.get("error").asText()).isEqualTo("attempt 1 of 1 lost: " + OOM_WORDS);
  }

  @Test
  void aRunSentAfterTheWorkerRanOutOfMemoryIsNotBlamedOnIt() throws Exception {
    worker("w1", 0);
    comesBackFromOutOfMemory("w1", "2026-12-08T10:00:08Z", "2026-12-08T09:50:00Z");
    clock.advance(Duration.ofMinutes(10));
    String id = submit(null);
    dispatcher.dispatchOnce();
    clock.advance(Duration.ofMinutes(2));
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    assertThat(job(id).get("errorCode").asText()).isEqualTo("not_reported");
  }

  @Test
  void theSameMarkerCountsOnceAndAStaleOneNotAtAll() throws Exception {
    worker("w1", 0);
    worker("w2", 4);
    String first = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run(job(first).get("carteId").asText(), first, "Running", null));
    clock.advance(Duration.ofSeconds(8));
    comesBackFromOutOfMemory("w1", "2026-12-08T10:00:07Z", "2026-12-08T10:00:05Z");
    assertThat(job(first).get("errorCode").asText()).isEqualTo("worker_out_of_memory");

    // The new process then goes silent and loses a run, within the window of that marker. The same registration comes
    // again (replayed, or from a worker that couldn't delete its marker): the run keeps its own reason.
    String second = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run(job(second).get("carteId").asText(), second, "Running", null));
    silence("w1", Duration.ofSeconds(61), "w2");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);
    comesBackFromOutOfMemory("w1", "2026-12-08T10:00:07Z", "2026-12-08T10:00:05Z");
    assertThat(job(second).get("errorCode").asText()).isEqualTo("worker_gone");

    // A marker from before the previous process started is a leftover: ignored.
    beatRuns("w2", 4, "");
    beatRuns("w1", 0, "");
    String third = submit(null);
    dispatcher.dispatchOnce();
    beatRuns("w1", 1, run(job(third).get("carteId").asText(), third, "Running", null));
    clock.advance(Duration.ofSeconds(8));
    comesBackFromOutOfMemory("w1", "2026-12-08T10:01:20Z", "2026-12-08T10:00:06Z");
    assertThat(job(third).get("errorCode").asText()).isEqualTo("worker_restarted");
  }
}

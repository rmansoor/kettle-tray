package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.CarteSigner;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.LogFetcher;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import io.github.rmansoor.tray.runs.StreamedLogs;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Kept logs built from the live stream (CWDI-651): the worker streams the run's lines, Tray keeps them and fetches from
 * the worker only what the stream missed.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.carte.allow-http=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.runs.logs.max-size=100KB",
    "tray.runs.logs.total-size=100KB"})
class StreamedKeptLogsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final AtomicInteger NONCES = new AtomicInteger();
  private static final String KEY = key();

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry r) {
    r.add("tray.runs.logs.key", () -> KEY);
  }

  private static String key() {
    byte[] b = new byte[32];
    new java.security.SecureRandom().nextBytes(b);
    return Base64.getEncoder().encodeToString(b);
  }

  @Autowired LogFetcher fetcher;
  @Autowired Dispatcher dispatcher;
  @Autowired StreamedLogs streamed;

  private RunLogStub carte;
  /** The worker's file of the run: line n (from 1) is its line number n. */
  private List<String> file = new ArrayList<>();
  private long seq;

  @BeforeEach
  void worker() throws Exception {
    streamed.forget("w1", "c1"); // the context, and this bean, outlive a test
    carte = new RunLogStub();
    carte.answers = this::answer;
    register(registration("w1", "w1", carte.url(), "{}").replace("\"startedAt\":",
        "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"run-details\",\"log-stream\"],\"startedAt\":")).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  /** As the worker's plugin does: from 0 the end of the log, from a line on the rest; no details. */
  private String answer(RunLogStub.Call call) {
    try {
      if (call.path().contains("trayDetails")) {
        return "{\"error\":\"unknown_run\"}";
      }
      int from = JSON.readTree(call.body()).path("fromLine").asInt();
      int first = from == 0 ? 0 : from - 1;
      StringBuilder text = new StringBuilder();
      file.subList(Math.min(first, file.size()), file.size()).forEach(l -> text.append(l).append('\n'));
      return JSON.writeValueAsString(Map.of("text", text.toString(), "nextLine", file.size() + 1, "truncated", false,
          "more", false, "running", false));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private List<RunLogStub.Call> logCalls() {
    return carte.calls.stream().filter(c -> !c.path().contains("trayDetails")).toList();
  }

  @Test
  void aWholeStreamIsKeptWithoutAskingTheWorkerForTheLog() throws Exception {
    String job = running("c1");
    file = List.of("line one", "line two", "line three");
    push(job, "c1", line(1, 0, "line one"), line(2, 1, "line two"));
    push(job, "c1", line(3, 2, "line three"), end(3, null));
    ended("c1");

    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("line one\nline two\nline three\n");
    assertThat(logCalls()).as("the log came from the stream").isEmpty();
    assertThat(streamed.peek("w1", "c1")).as("forgotten once kept").isEmpty();
  }

  @Test
  void whatTheStreamMissedIsFetchedFromItsLastLineOn() throws Exception {
    String job = running("c1");
    file = List.of("l1", "l2", "l3", "l4", "l5");
    push(job, "c1", line(1, 0, "l1"), line(2, 1, "l2"));
    // the push with line 3 was lost
    push(job, "c1", line(4, 3, "l4"), end(5, null));
    ended("c1");

    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("l1\nl2\nl3\nl4\nl5\n");
    assertThat(logCalls().stream().map(c -> c.body().contains("\"fromLine\":3")).toList()).contains(true);
  }

  @Test
  void aHeartbeatBeforeTheStreamsEndWaitsAFewSecondsForIt() throws Exception {
    String job = running("c1");
    file = List.of("l1", "l2");
    push(job, "c1", line(1, 0, "l1"), line(2, 1, "l2"));
    endedNow("c1");

    assertThat(fetcher.fetchNext()).as("claimed, and put off").isTrue();
    assertThat(logCalls()).isEmpty();
    assertThat(fetcher.fetchNext()).as("not due again yet").isFalse();

    push(job, "c1", end(2, null));
    clock.advance(java.time.Duration.ofSeconds(3));
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("l1\nl2\n");
    assertThat(logCalls()).as("kept from the stream").isEmpty();
  }

  @Test
  void aStreamWhoseEndNeverComesIsFetchedAfterHalfAMinute() throws Exception {
    String job = running("c1");
    file = List.of("l1", "l2", "l3");
    push(job, "c1", line(1, 0, "l1"));
    endedNow("c1");
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(logCalls()).isEmpty();

    clock.advance(java.time.Duration.ofSeconds(31));
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("l1\nl2\nl3\n");
    assertThat(logCalls().stream().anyMatch(c -> c.body().contains("\"fromLine\":2"))).isTrue();
  }

  @Test
  void aRunThatEndedBeforeItsFirstLinesCameWaitsForThem() throws Exception {
    String job = running("c1");
    file = List.of("l1");
    endedNow("c1"); // the run's status went before its lines, which wait half a second on the worker
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(logCalls()).as("put off").isEmpty();

    push(job, "c1", line(1, 0, "l1"), end(1, null));
    clock.advance(java.time.Duration.ofSeconds(3));
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("l1\n");
    assertThat(logCalls()).isEmpty();
  }

  @Test
  void aLogNeverStreamedIsFetchedAsBefore() throws Exception {
    running("c1");
    file = List.of("l1", "l2");
    ended("c1");
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(kept("c1")).isEqualTo("l1\nl2\n");
  }

  @Test
  void logLinesStayOutOfTheLiveStreamAndALongOneIsCutNotRefused() throws Exception {
    String job = running("c1");
    push(job, "c1", event("log", "{\"message\":\"live\"}"), line(1, 0, "x".repeat(40_000)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(2));
    mvc.perform(get("/api/v1/runs/" + job + "/events?from=0").header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.events.length()").value(1))
        .andExpect(jsonPath("$.events[0].kind").value("log"));
    String text = streamed.peek("w1", "c1").orElseThrow().text();
    assertThat(text).endsWith(StreamedLogs.CUT + "\n");
    assertThat(text.length()).isLessThanOrEqualTo(StreamedLogs.MAX_LINE + 1);
  }

  @Test
  void aWorkerThatCantStreamIsFetchedAtOnce() throws Exception {
    RunLogStub old = new RunLogStub();
    old.answers = this::answer;
    try {
      register(registration("w3", "w3", old.url(), "{}").replace("\"startedAt\":",
          "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"run-details\"],\"startedAt\":"))
          .andExpect(status().isOk());
      String jobId = submit("\"requiredLabels\":{\"nowhere\":\"x\"}");
      Timestamp now = Timestamp.from(clock.instant());
      jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w3', carte_id = 'c3', dispatched_at = ?, started_at = ?,"
          + " attempts = attempts + 1 WHERE job_id = ?").params(now, now, jobId).update();
      file = List.of("old");
      beat("w3", """
          {"seq":1,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1,"heapMaxBytes":2,"threadCount":1,"uptimeMs":1,
           "slotsInUse":0},"runs":[{"carteId":"c3","kind":"trans","name":"load_dw","status":"Finished",
           "startedAt":"2026-12-08T09:00:00Z","endedAt":"%s"}]}""".formatted(T0.minusSeconds(5))).andExpect(status().isOk());
      assertThat(fetcher.fetchNext()).isTrue();
      assertThat(old.calls).as("fetched at once").isNotEmpty();
    } finally {
      old.close();
    }
  }

  @Test
  void workersAreToldToStreamTheLogsTrayKeeps() throws Exception {
    DispatchTest.StubCarte w = new DispatchTest.StubCarte();
    try {
      register(registration("w2", "w2", w.url(), "{\"pool\":\"w2\"}").replace("\"startedAt\":",
          "\"capabilities\":[\"signed-dispatch\",\"log-stream\"],\"startedAt\":")).andExpect(status().isOk());
      submit("\"requiredLabels\":{\"pool\":\"w2\"}");
      dispatcher.dispatchOnce();
      assertThat(w.bodies).hasSize(1);
      assertThat(w.bodies.get(0).path("keepLog").asBoolean()).isTrue();
    } finally {
      w.server.stop(0);
    }
  }

  // ------------------------------------------------------------------ helpers

  private String submit(String extra) throws Exception {
    String body = """
        {"kind":"trans","source":{"type":"file","path":"/etl/load_dw.ktr"}%s}"""
        .formatted(extra == null ? "" : "," + extra);
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()));
    return JSON.readTree(answer).get("jobId").asText();
  }

  /** A job running on w1 as Carte run {@code carteId}. */
  private String running(String carteId) throws Exception {
    String jobId = submit("\"requiredLabels\":{\"nowhere\":\"x\"}");
    Timestamp now = Timestamp.from(clock.instant());
    jdbc.sql("""
        UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1', carte_id = ?, dispatched_at = ?, started_at = ?,
          attempts = attempts + 1 WHERE job_id = ?""").params(carteId, now, now, jobId).update();
    return jobId;
  }

  private void ended(String carteId) throws Exception {
    endedNow(carteId);
    clock.advance(java.time.Duration.ofMinutes(1)); // past the first pause
  }

  private void endedNow(String carteId) throws Exception {
    beat("w1", """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1,"heapMaxBytes":2,"threadCount":1,"uptimeMs":1,
         "slotsInUse":0},"runs":[{"carteId":"%s","kind":"trans","name":"load_dw","status":"Finished",
         "startedAt":"2026-12-08T09:00:00Z","endedAt":"%s"}]}""".formatted(++seq, carteId, T0.minusSeconds(5)))
        .andExpect(status().isOk());
  }

  private String kept(String carteId) throws Exception {
    ResultActions r = mvc.perform(get("/api/v1/runs/{w}/{c}/kept/log?from=0", "w1", carteId)
        .header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isOk());
    return JSON.readTree(body(r)).path("text").asText();
  }

  private ResultActions push(String runId, String carteId, String... events) throws Exception {
    String path = "/api/v1/runs/" + runId + "/events";
    String batch = """
        {"workerId":"w1","carteId":"%s","events":[%s]}""".formatted(carteId, String.join(",", events));
    String nonce = "test-nonce-" + String.format("%08d", NONCES.incrementAndGet());
    String signature = CarteSigner.sign(CarteSigner.key(new WorkerSecrets().hash(secrets.get("w1"))), "POST", path,
        batch.getBytes(StandardCharsets.UTF_8), clock.instant().getEpochSecond(), nonce);
    return mvc.perform(post(path).header("Authorization", "Bearer " + WORKER_TOKEN).header(CarteSigner.HEADER, signature)
        .contentType(MediaType.APPLICATION_JSON).content(batch));
  }

  private static String line(int nr, int prev, String text) throws Exception {
    return event("logline", JSON.writeValueAsString(Map.of("nr", nr, "prev", prev, "text", text)));
  }

  private static String end(int lastLine, Integer gapFrom) throws Exception {
    return event("end", JSON.writeValueAsString(gapFrom == null ? Map.of("state", "finished", "lastLine", lastLine)
        : Map.of("state", "finished", "lastLine", lastLine, "gapFrom", gapFrom)));
  }

  private static String event(String kind, String dataJson) {
    return """
        {"kind":"%s","at":1797108704734,"source":{"type":"run"},"data":%s}""".formatted(kind, dataJson);
  }
}

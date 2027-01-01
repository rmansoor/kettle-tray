package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.history.HistoryRepository;
import io.github.rmansoor.tray.jobs.Dispatcher;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/**
 * Long runs on their own workers (CWDI-652): with a worker labelled {@code pool=long}, runs tagged long, or whose last
 * runs took longer than {@code tray.long-runs.hours} at the median, go only there, and other runs never do.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "tray.carte.allow-http=true",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.longRuns.hours=3"})
class LongRunPoolTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired Dispatcher dispatcher;
  @Autowired HistoryRepository history;

  private final Map<String, DispatchTest.StubCarte> cartes = new HashMap<>();
  private final Map<String, Long> seqs = new HashMap<>();

  @AfterEach
  void stopCartes() {
    cartes.values().forEach(c -> c.server.stop(0));
  }

  private DispatchTest.StubCarte worker(String id, String labels) throws Exception {
    DispatchTest.StubCarte c = new DispatchTest.StubCarte();
    c.numbered = true;
    cartes.put(id, c);
    register(registration(id, id, c.url(), labels)).andExpect(status().isOk());
    beat(id, """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":0},"runs":[]}"""
        .formatted(seqs.merge(id, 1L, Long::sum))).andExpect(status().isOk());
    return c;
  }

  private String submit(String extra) throws Exception {
    String body = """
        {"kind":"job","source":{"type":"file","path":"/etl/nightly.kjb"}%s}""".formatted(extra == null ? "" : "," + extra);
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + SUBMIT_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()));
    return JSON.readTree(answer).get("jobId").asText();
  }

  private JsonNode job(String id) throws Exception {
    return JSON.readTree(body(adminGet("/api/v1/jobs/{id}", id).andExpect(status().isOk())));
  }

  @Test
  void withoutALongPoolATaggedRunGoesAnywhere() throws Exception {
    worker("w1", "{}");
    String id = submit("\"longRun\":true");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(id).get("workerId").asText()).isEqualTo("w1");
  }

  @Test
  void aTaggedRunGoesToTheLongPoolAndOtherRunsNeverDo() throws Exception {
    DispatchTest.StubCarte shortWorker = worker("w1", "{}");
    DispatchTest.StubCarte longWorker = worker("long1", "{\"pool\":\"long\"}");

    String longJob = submit("\"longRun\":true");
    assertThat(dispatcher.dispatchOnce()).isEqualTo(1);
    assertThat(job(longJob).get("workerId").asText()).isEqualTo("long1");
    assertThat(job(longJob).get("longRun").asBoolean()).isTrue();

    for (int i = 0; i < 6; i++) { // more than w1's 4 slots: the rest wait rather than use the idle long worker
      submit(null);
    }
    dispatcher.dispatchOnce();
    assertThat(longWorker.bodies).hasSize(1);
    assertThat(shortWorker.bodies).hasSize(4);
  }

  @Test
  void aShortRunWaitsWhenOnlyTheLongPoolIsFree() throws Exception {
    worker("long1", "{\"pool\":\"long\"}");
    String id = submit(null);
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("no_matching_worker");
  }

  @Test
  void aLongRunWaitsWithItsOwnReasonWhileNoLongWorkerIsOnline() throws Exception {
    worker("w1", "{}");
    worker("long1", "{\"pool\":\"long\"}");
    jdbc.sql("UPDATE tray_worker SET state = 'OFFLINE' WHERE worker_id = 'long1'").update();

    String id = submit("\"longRun\":true");
    assertThat(dispatcher.dispatchOnce()).isZero();
    JsonNode j = job(id);
    assertThat(j.get("state").asText()).isEqualTo("QUEUED");
    assertThat(j.get("waitingCode").asText()).isEqualTo("no_long_run_worker");
  }

  @Test
  void aPipelineWhoseLastRunsTookLongerThanTheLimitIsALongRun() throws Exception {
    DispatchTest.StubCarte shortWorker = worker("w1", "{}");
    DispatchTest.StubCarte longWorker = worker("long1", "{\"pool\":\"long\"}");
    String first = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(first).get("workerId").asText()).isEqualTo("w1");
    String key = jdbc.sql("SELECT pipeline_key FROM tray_job WHERE job_id = ?").param(first).query(String.class).single();
    long hours = Duration.ofHours(1).toMillis();
    for (long ms : new long[] {5 * hours, 6 * hours, 1 * hours, 7 * hours, 5 * hours}) { // median 5 h
      history.insertRun(key, first, "long1", "FINISHED", T0, ms, null, null, null);
    }

    String next = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(next).get("workerId").asText()).isEqualTo("long1");
    assertThat(longWorker.bodies).hasSize(1);
    assertThat(shortWorker.bodies).hasSize(1);
  }

  @Test
  void theLimitIsASetting() throws Exception {
    worker("w1", "{}");
    worker("long1", "{\"pool\":\"long\"}");
    String first = submit(null);
    dispatcher.dispatchOnce();
    String key = jdbc.sql("SELECT pipeline_key FROM tray_job WHERE job_id = ?").param(first).query(String.class).single();
    for (int i = 0; i < 3; i++) { // 3.5 h: long with tray.longRuns.hours=3, not with the default 4
      history.insertRun(key, first, "w1", "FINISHED", T0, Duration.ofMinutes(210).toMillis(), null, null, null);
    }
    String next = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(next).get("workerId").asText()).isEqualTo("long1");
  }

  @Test
  void aPipelineUsuallyFasterThanTheLimitIsNot() throws Exception {
    worker("w1", "{}");
    worker("long1", "{\"pool\":\"long\"}");
    String first = submit(null);
    dispatcher.dispatchOnce();
    String key = jdbc.sql("SELECT pipeline_key FROM tray_job WHERE job_id = ?").param(first).query(String.class).single();
    long hours = Duration.ofHours(1).toMillis();
    for (long ms : new long[] {5 * hours, 1 * hours, 1 * hours, 2 * hours, 9 * hours}) { // median 2 h
      history.insertRun(key, first, "w1", "FINISHED", T0, ms, null, null, null);
    }
    String next = submit(null);
    dispatcher.dispatchOnce();
    assertThat(job(next).get("workerId").asText()).isEqualTo("w1");
  }
}

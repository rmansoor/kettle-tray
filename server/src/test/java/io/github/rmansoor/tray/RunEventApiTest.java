package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.CarteSigner;
import io.github.rmansoor.tray.jobs.JobSupervisor;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The run event relay through the API (CWDI-209): a worker's signed pushes, who may read a run's events, how a
 * stream ends, and resuming it.
 */
class RunEventApiTest extends ApiTestSupport {

  /** Named submit tokens, from application-test.properties (tray.submitters.*). */
  static final String PIPELINES_TOKEN = "test-pipelines-token-0001";
  static final String SCHEDULER_TOKEN = "test-scheduler-token-0002";

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final AtomicInteger NONCES = new AtomicInteger();

  @Autowired JobSupervisor supervisor;

  // ------------------------------------------------------------------ push

  @Test
  void theJobsWorkerPushesSignedEventsAndTheSubmitterReadsThemBack() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");

    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}"), event("log", "{\"message\":\"Starting\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accepted").value(2));

    ResultActions r = read(id, PIPELINES_TOKEN, "?from=0")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events.length()").value(2))
        .andExpect(jsonPath("$.events[0].kind").value("status"))
        .andExpect(jsonPath("$.events[1].kind").value("log"))
        .andExpect(jsonPath("$.events[0].runId").value(id))
        .andExpect(jsonPath("$.ended").value(false));
    assertMatchesResponse("/runs/{runId}/events", "get", 200, body(r));
    JsonNode events = JSON.readTree(body(r)).get("events");
    assertThat(events.get(1).get("seq").asLong()).isEqualTo(events.get(0).get("seq").asLong() + 1);
  }

  @Test
  void anUnsignedOrBadlySignedPushIsRefused() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    String path = "/api/v1/runs/" + id + "/events";
    String batch = batch("w1", "carte-1", event("status", "{}"));

    ResultActions unsigned = pushRaw(path, batch, null).andExpect(status().isUnauthorized());
    assertMatches("Error", body(unsigned));
    pushRaw(path, batch, "v1 t=1,n=short,s=x").andExpect(status().isUnauthorized());
    // Signed with another secret than w1's.
    pushRaw(path, batch, sign("another-secret-0123456789", path, batch)).andExpect(status().isUnauthorized());
    // Signed for another run.
    pushRaw(path, batch, sign(secrets.get("w1"), path.replace(id, "00000000-0000-0000-0000-000000000000"), batch))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void aSignedPushCantBeReplayedOrUsedLate() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    String path = "/api/v1/runs/" + id + "/events";
    String batch = batch("w1", "carte-1", event("status", "{}"));
    String signature = sign(secrets.get("w1"), path, batch);

    pushRaw(path, batch, signature).andExpect(status().isOk());
    pushRaw(path, batch, signature).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.message").value("this signed push was already used"));

    String late = sign(secrets.get("w1"), path, batch);
    clock.advance(Duration.ofSeconds(61));
    pushRaw(path, batch, late).andExpect(status().isUnauthorized());
  }

  @Test
  void aWorkerCantPushForAnotherWorkersJobEvenWithItsOwnSignature() throws Exception {
    online("w1");
    online("w2");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");

    // w2 signs correctly as itself: the job isn't its.
    push(id, "w2", "carte-1", event("status", "{}")).andExpect(status().isForbidden());
    // w2 claims to be w1: its signature doesn't match w1's secret.
    String path = "/api/v1/runs/" + id + "/events";
    String batch = batch("w1", "carte-1", event("status", "{}"));
    pushRaw(path, batch, sign(secrets.get("w2"), path, batch)).andExpect(status().isUnauthorized());
  }

  @Test
  void onlyTheCurrentRunOfADispatchedJobMayPush() throws Exception {
    online("w1");
    String queued = submit(PIPELINES_TOKEN, null);
    push(queued, "w1", "carte-1", event("status", "{}")).andExpect(status().isForbidden());

    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-0", event("status", "{}")).andExpect(status().isForbidden());

    push("00000000-0000-4000-8000-000000000000", "w1", "carte-1", event("status", "{}"))
        .andExpect(status().isNotFound());
    push(id, "ghost", "carte-1", event("status", "{}")).andExpect(status().isNotFound());
  }

  @Test
  void rowsAndOversizedEventsAreRefused() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("rows", "{\"rows\":[[1,2]]}")).andExpect(status().isBadRequest());
    push(id, "w1", "carte-1", event("log", "{\"message\":\"" + "x".repeat(17_000) + "\"}"))
        .andExpect(status().isBadRequest());
    pushRaw("/api/v1/runs/" + id + "/events", "not json", null).andExpect(status().isBadRequest());
  }

  @Test
  void pushNeedsTheRegistrationToken() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    String path = "/api/v1/runs/" + id + "/events";
    String batch = batch("w1", "carte-1", event("status", "{}"));
    for (String token : new String[] {ADMIN_TOKEN, PIPELINES_TOKEN}) {
      mvc.perform(post(path).header("Authorization", "Bearer " + token).header(CarteSigner.HEADER,
          sign(secrets.get("w1"), path, batch)).contentType(MediaType.APPLICATION_JSON).content(batch))
          .andExpect(status().isForbidden());
    }
  }

  // ------------------------------------------------------------------ who may read

  @Test
  void theJobRecordsWhichSubmitterQueuedIt() throws Exception {
    for (String[] c : new String[][] {{PIPELINES_TOKEN, "pipelines"}, {SCHEDULER_TOKEN, "scheduler"},
        {SUBMIT_TOKEN, "submitter"}, {ADMIN_TOKEN, "admin"}}) {
      String id = submit(c[0], null);
      adminGet("/api/v1/jobs/{id}", id).andExpect(jsonPath("$.submittedBy").value(c[1]));
    }
  }

  @Test
  void onlyTheSubmitterAndAdminsMayReadARunsEvents() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("end", "{\"state\":\"finished\"}")).andExpect(status().isOk());

    read(id, PIPELINES_TOKEN, "").andExpect(status().isOk());
    read(id, ADMIN_TOKEN, "").andExpect(status().isOk());
    // Another submitter, and the default submit token, get what an unknown run gets.
    for (String token : new String[] {SCHEDULER_TOKEN, SUBMIT_TOKEN}) {
      ResultActions r = read(id, token, "").andExpect(status().isNotFound());
      assertMatches("Error", body(r));
    }
    read(id, WORKER_TOKEN, "").andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/runs/{id}/events", id)).andExpect(status().isUnauthorized());
  }

  @Test
  void holdersOfTheDefaultSubmitTokenShareOneIdentity() throws Exception {
    online("w1");
    String id = running(submit(SUBMIT_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("end", "{\"state\":\"finished\"}")).andExpect(status().isOk());
    read(id, SUBMIT_TOKEN, "").andExpect(status().isOk());
    read(id, PIPELINES_TOKEN, "").andExpect(status().isNotFound());
  }

  @Test
  void anUnknownOrMalformedRunIdIsNotFound() throws Exception {
    read("00000000-0000-4000-8000-000000000000", ADMIN_TOKEN, "").andExpect(status().isNotFound());
    read("not-a-uuid", ADMIN_TOKEN, "").andExpect(status().isNotFound());
  }

  // ------------------------------------------------------------------ how a stream ends

  @Test
  void aJobWhoseWorkerGoesOfflineEndsItsStreamAsLost() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}")).andExpect(status().isOk());

    offline("w1");
    assertThat(supervisor.superviseOnce()).isEqualTo(1);

    read(id, PIPELINES_TOKEN, "")
        .andExpect(jsonPath("$.events[1].kind").value("end"))
        .andExpect(jsonPath("$.events[1].data.state").value("lost"))
        .andExpect(jsonPath("$.events[1].data.synthetic").value(true))
        .andExpect(jsonPath("$.events[1].data.reason").value("worker w1 went OFFLINE while it held the job"))
        .andExpect(jsonPath("$.ended").value(true));
  }

  @Test
  void aLostJobQueuedAgainKeepsItsStreamOpenForTheNextAttempt() throws Exception {
    online("w1");
    online("w2");
    String id = running(submit(PIPELINES_TOKEN, "\"maxAttempts\":2"), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}")).andExpect(status().isOk());

    offline("w1");
    supervisor.superviseOnce();
    // The lost worker may no longer push for it.
    push(id, "w1", "carte-1", event("log", "{\"message\":\"late\"}")).andExpect(status().isForbidden());
    // The next attempt's worker can.
    running(id, "w2", "carte-9");
    push(id, "w2", "carte-9", event("status", "{\"state\":\"running\"}")).andExpect(status().isOk());

    read(id, PIPELINES_TOKEN, "")
        .andExpect(jsonPath("$.events.length()").value(3))
        .andExpect(jsonPath("$.events[1].data.state").value("requeued"))
        .andExpect(jsonPath("$.ended").value(false));
  }

  @Test
  void aCancelledJobsStreamEnds() throws Exception {
    String id = submit(PIPELINES_TOKEN, null);
    mvc.perform(post("/api/v1/jobs/{id}/cancel", id).header("Authorization", "Bearer " + PIPELINES_TOKEN))
        .andExpect(status().isOk());
    read(id, PIPELINES_TOKEN, "")
        .andExpect(jsonPath("$.events[0].kind").value("end"))
        .andExpect(jsonPath("$.events[0].data.state").value("cancelled"))
        .andExpect(jsonPath("$.ended").value(true));
  }

  @Test
  void aRunEndReportedInAHeartbeatEndsTheStream() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}")).andExpect(status().isOk());

    beat("w1", beatWithRun(1, "carte-1", "Finished", id)).andExpect(status().isOk());

    read(id, PIPELINES_TOKEN, "")
        .andExpect(jsonPath("$.events[1].kind").value("end"))
        .andExpect(jsonPath("$.events[1].data.state").value("finished"))
        .andExpect(jsonPath("$.ended").value(true));
  }

  @Test
  void aStaleRunsReportDoesntEndTheCurrentStream() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}")).andExpect(status().isOk());

    // Another Carte run carrying the same TRAY_JOB_ID (an earlier attempt, or a copied variable) finishes.
    beat("w1", beatWithRun(1, "carte-0", "Finished", id)).andExpect(status().isOk());

    read(id, PIPELINES_TOKEN, "")
        .andExpect(jsonPath("$.events.length()").value(1))
        .andExpect(jsonPath("$.ended").value(false));
  }

  @Test
  void anEndedJobWhoseEventsAreGoneReadsAsEnded() throws Exception {
    String id = submit(PIPELINES_TOKEN, null);
    jdbc.sql("UPDATE tray_job SET state = 'FINISHED' WHERE job_id = ?").params(id).update();

    read(id, PIPELINES_TOKEN, "").andExpect(status().isOk())
        .andExpect(jsonPath("$.events").isEmpty())
        .andExpect(jsonPath("$.ended").value(true));
    sse(id, PIPELINES_TOKEN, null).andExpect(status().isNoContent());
  }

  // ------------------------------------------------------------------ resuming, SSE

  @Test
  void aReaderResumesAfterTheLastEventItHas() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{}"), event("log", "{}"), event("metrics", "{}"))
        .andExpect(status().isOk());
    JsonNode all = JSON.readTree(body(read(id, PIPELINES_TOKEN, ""))).get("events");
    long first = all.get(0).get("seq").asLong();

    mvc.perform(get("/api/v1/runs/{id}/events", id).header("Authorization", "Bearer " + PIPELINES_TOKEN)
        .header("Last-Event-ID", String.valueOf(first)))
        .andExpect(jsonPath("$.events[*].kind").value(org.hamcrest.Matchers.contains("log", "metrics")));
    read(id, PIPELINES_TOKEN, "?from=" + (first + 2))
        .andExpect(jsonPath("$.events[*].kind").value(org.hamcrest.Matchers.contains("metrics")));
  }

  @Test
  void sseSendsEachEventWithItsIdAndThen204OnceTheStreamHasEnded() throws Exception {
    online("w1");
    String id = running(submit(PIPELINES_TOKEN, null), "w1", "carte-1");
    push(id, "w1", "carte-1", event("status", "{\"state\":\"running\"}"), event("end", "{\"state\":\"finished\"}"))
        .andExpect(status().isOk());

    MvcResult r = sse(id, PIPELINES_TOKEN, null).andExpect(status().isOk()).andReturn();
    assertThat(r.getResponse().getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
    String text = r.getResponse().getContentAsString();
    String[] frames = text.trim().split("\n\n");
    assertThat(frames).hasSize(2);
    assertThat(frames[0]).startsWith("id: ").contains("\nevent: status\ndata: {");
    assertThat(frames[1]).contains("\nevent: end\n");
    String lastId = frames[1].substring(4, frames[1].indexOf('\n'));

    // Reconnecting after the end: 204, so an EventSource stops.
    sse(id, PIPELINES_TOKEN, lastId).andExpect(status().isNoContent());
  }

  // ------------------------------------------------------------------ helpers

  private void online(String id) throws Exception {
    register(registration(id)).andExpect(status().isOk());
  }

  private String submit(String token, String extra) throws Exception {
    String body = """
        {"kind":"trans","source":{"type":"file","path":"/etl/load_dw.ktr"}%s}"""
        .formatted(extra == null ? "" : "," + extra);
    String answer = body(mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()));
    return JSON.readTree(answer).get("jobId").asText();
  }

  /** As the dispatcher leaves a job once its worker reports the run: RUNNING there, attempt counted. */
  private String running(String jobId, String workerId, String carteId) {
    Timestamp now = Timestamp.from(clock.instant());
    jdbc.sql("""
        UPDATE tray_job SET state = 'RUNNING', worker_id = ?, carte_id = ?, dispatched_at = ?, started_at = ?,
          attempts = attempts + 1 WHERE job_id = ?""").params(workerId, carteId, now, now, jobId).update();
    return jobId;
  }

  private void offline(String workerId) {
    jdbc.sql("UPDATE tray_worker SET state = 'OFFLINE' WHERE worker_id = ?").params(workerId).update();
  }

  private ResultActions push(String runId, String workerId, String carteId, String... events) throws Exception {
    String path = "/api/v1/runs/" + runId + "/events";
    String batch = batch(workerId, carteId, events);
    String secret = secrets.get(workerId);
    return pushRaw(path, batch, secret == null ? null : sign(secret, path, batch));
  }

  private ResultActions pushRaw(String path, String body, String signature) throws Exception {
    var request = post(path).header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body);
    if (signature != null) {
      request.header(CarteSigner.HEADER, signature);
    }
    return mvc.perform(request);
  }

  /** Signs like the worker's RunEventPusher: the key from the secret's hash, over method, path, now and the body. */
  private String sign(String secret, String path, String body) {
    String nonce = "test-nonce-" + String.format("%08d", NONCES.incrementAndGet());
    return CarteSigner.sign(CarteSigner.key(new WorkerSecrets().hash(secret)), "POST", path,
        body.getBytes(StandardCharsets.UTF_8), clock.instant().getEpochSecond(), nonce);
  }

  private ResultActions read(String runId, String token, String query) throws Exception {
    return mvc.perform(get("/api/v1/runs/" + runId + "/events" + query).header("Authorization", "Bearer " + token));
  }

  private ResultActions sse(String runId, String token, String lastEventId) throws Exception {
    var request = get("/api/v1/runs/{id}/events", runId).header("Authorization", "Bearer " + token)
        .accept(MediaType.TEXT_EVENT_STREAM);
    if (lastEventId != null) {
      request.header("Last-Event-ID", lastEventId);
    }
    return mvc.perform(request);
  }

  private static String beatWithRun(long seq, String carteId, String status, String jobId) {
    return """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":0.5,"threadCount":90,"uptimeMs":60000,"slotsInUse":0},
         "runs":[{"carteId":"%s","kind":"trans","name":"load_dw","status":"%s","startedAt":"2026-12-08T10:00:01Z",
         "endedAt":"2026-12-08T10:00:10Z","trayJobId":"%s"}]}""".formatted(seq, carteId, status, jobId);
  }

  private static String batch(String workerId, String carteId, String... events) {
    return """
        {"workerId":"%s","carteId":"%s","events":[%s]}""".formatted(workerId, carteId, String.join(",", events));
  }

  private static String event(String kind, String dataJson) {
    return """
        {"kind":"%s","at":1797108704734,"source":{"type":"run"},"data":%s}""".formatted(kind, dataJson);
  }
}

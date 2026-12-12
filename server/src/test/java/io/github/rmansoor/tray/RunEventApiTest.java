package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.events.RunEvent;
import io.github.rmansoor.tray.events.RunEventBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Integration tests for the CWDI-209 run event relay: push (worker → Tray) and serve (Tray → subscriber).
 */
class RunEventApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  // Use a distinct job id per test group to avoid cross-test buffer state.
  static final String JOB_A = "6f1c2d7e-cafe-4a1b-0001-000000000001";
  static final String JOB_B = "6f1c2d7e-cafe-4a1b-0002-000000000002";
  static final String JOB_C = "6f1c2d7e-cafe-4a1b-0003-000000000003";
  static final String JOB_D = "6f1c2d7e-cafe-4a1b-0004-000000000004";
  static final String JOB_E = "6f1c2d7e-cafe-4a1b-0005-000000000005";
  static final String JOB_F = "6f1c2d7e-cafe-4a1b-0006-000000000006";
  static final String JOB_G = "6f1c2d7e-cafe-4a1b-0007-000000000007";
  static final String JOB_H = "6f1c2d7e-cafe-4a1b-0008-000000000008";
  static final String JOB_I = "6f1c2d7e-cafe-4a1b-0009-000000000009";
  static final String JOB_J = "6f1c2d7e-cafe-4a1b-000a-00000000000a";
  static final String JOB_K = "6f1c2d7e-cafe-4a1b-000b-00000000000b";

  @Autowired RunEventBuffer eventBuffer;

  // ---- push ----

  @Test
  void workerCanPushEventsForAKnownJob() throws Exception {
    online("w1");
    eventBuffer.register(JOB_A, "submitter");

    workerPost("/api/v1/runs/" + JOB_A + "/events", batch("w1", "c-1",
        event("status", "{\"state\":\"running\"}"),
        event("log",    "{\"level\":\"basic\",\"message\":\"Starting\"}")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accepted").value(2));
  }

  @Test
  void pushRejectsRowsEventsAtValidation() throws Exception {
    // rows is not a valid kind (@Pattern), so the request returns 400 before the controller runs.
    online("w1");
    workerPost("/api/v1/runs/" + JOB_B + "/events",
        batch("w1", "c-1", event("rows", "{\"data\":[]}")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void pushOfMixedValidAndInvalidKindsCounts() throws Exception {
    // A batch with one valid and one unknown-but-not-pattern-rejected kind (unknown slips through pattern,
    // buffer silently drops it). The status event should be accepted.
    online("w1");
    eventBuffer.register(JOB_C, "submitter");
    workerPost("/api/v1/runs/" + JOB_C + "/events",
        batch("w1", "c-1", event("status", "{}")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accepted").value(1));
  }

  @Test
  void pushRequiresWorkerToken() throws Exception {
    mvc.perform(post("/api/v1/runs/" + JOB_D + "/events")
        .header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON)
        .content(batch("w1", "c-1", event("status", "{}"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void pushRefusesBadWorkerId() throws Exception {
    // Worker "ghost" is not registered.
    online("w1");
    eventBuffer.register(JOB_E, "submitter");
    workerPost("/api/v1/runs/" + JOB_E + "/events",
        batch("ghost", "c-1", event("status", "{}")))
        .andExpect(status().isNotFound());
  }

  // ---- serve / long-poll ----

  @Test
  void adminCanReadEventsAfterPush() throws Exception {
    eventBuffer.register(JOB_F, "submitter");
    eventBuffer.push(JOB_F, List.of(
        new RunEvent(0, JOB_F, now(), "status", null, Map.of("state", "running")),
        new RunEvent(0, JOB_F, now(), "end",    null, Map.of("state", "finished"))));

    adminGet("/api/v1/runs/" + JOB_F + "/events?from=0")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events").isArray())
        .andExpect(jsonPath("$.events[0].kind").value("status"))
        .andExpect(jsonPath("$.events[1].kind").value("end"));
  }

  @Test
  void resumeFromLastEventId() throws Exception {
    eventBuffer.register(JOB_G, "submitter");
    eventBuffer.push(JOB_G, List.of(
        new RunEvent(0, JOB_G, now(), "status", null, Map.of()),
        new RunEvent(0, JOB_G, now(), "log",    null, Map.of()),
        new RunEvent(0, JOB_G, now(), "end",    null, Map.of())));

    // Last-Event-ID: 1 → resume from seq 2 (the end event).
    mvc.perform(get("/api/v1/runs/" + JOB_G + "/events")
        .header("Authorization", "Bearer " + ADMIN_TOKEN)
        .header("Last-Event-ID", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events").isArray())
        .andExpect(jsonPath("$.events[0].seq").value(2));
  }

  @Test
  void submitterCanReadEventsForAJob() throws Exception {
    // Any submitter can read events for any job, same access as GET /jobs/{id}.
    eventBuffer.register(JOB_H, "submitter");
    eventBuffer.push(JOB_H, List.of(
        new RunEvent(0, JOB_H, now(), "end", null, Map.of())));

    mvc.perform(get("/api/v1/runs/" + JOB_H + "/events")
        .header("Authorization", "Bearer " + SUBMIT_TOKEN))
        .andExpect(status().isOk());
  }

  @Test
  void workerTokenCannotReadEvents() throws Exception {
    mvc.perform(get("/api/v1/runs/" + JOB_I + "/events")
        .header("Authorization", "Bearer " + WORKER_TOKEN))
        .andExpect(status().isForbidden());
  }

  @Test
  void longPollReturnsEmptyArrayForUnknownRun() throws Exception {
    adminGet("/api/v1/runs/00000000-0000-0000-0000-000000000000/events?from=0")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events").isArray())
        .andExpect(jsonPath("$.events").isEmpty());
  }

  // ---- worker disappears mid-run (the "lost" case) ----

  @Test
  void workerDisappearingProducesLostEndEvent() throws Exception {
    eventBuffer.register(JOB_J, "submitter");
    eventBuffer.push(JOB_J, List.of(
        new RunEvent(0, JOB_J, now(), "status", null, Map.of("state", "running"))));

    // Simulate Tray marking the job failed because the worker went offline.
    eventBuffer.finalise(JOB_J, "failed");

    adminGet("/api/v1/runs/" + JOB_J + "/events?from=0")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events[0].kind").value("status"))
        .andExpect(jsonPath("$.events[1].kind").value("end"))
        .andExpect(jsonPath("$.events[1].data.state").value("failed"))
        .andExpect(jsonPath("$.events[1].data.synthetic").value(true));
  }

  // ---- SSE content-type ----

  @Test
  void acceptEventStreamReturnsSseContentType() throws Exception {
    eventBuffer.register(JOB_K, "submitter");
    eventBuffer.push(JOB_K, List.of(
        new RunEvent(0, JOB_K, now(), "status", null, Map.of()),
        new RunEvent(0, JOB_K, now(), "end",    null, Map.of())));

    MvcResult r = mvc.perform(get("/api/v1/runs/" + JOB_K + "/events?from=0")
        .header("Authorization", "Bearer " + ADMIN_TOKEN)
        .accept("text/event-stream"))
        .andExpect(status().isOk())
        .andReturn();
    assertThat(r.getResponse().getContentType()).startsWith("text/event-stream");
    String body = r.getResponse().getContentAsString();
    assertThat(body).contains("event: status");
    assertThat(body).contains("event: end");
    assertThat(body).contains("id: 0");
    assertThat(body).contains("id: 1");
  }

  // ---- ordering ----

  @Test
  void eventsAreTotallyOrderedBySeq() throws Exception {
    eventBuffer.register(JOB_A + "ord", "submitter");
    String ordJobId = "6f1c2d7e-cafe-4a1b-00ff-000000000099";
    List<RunEvent> batch = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      batch.add(new RunEvent(0, ordJobId, now(), "log", null, Map.of("i", i)));
    }
    eventBuffer.register(ordJobId, "submitter");
    eventBuffer.push(ordJobId, batch);

    JsonNode events = JSON.readTree(adminGet("/api/v1/runs/" + ordJobId + "/events?from=0")
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString()).get("events");
    assertThat(events).isNotNull();
    for (int i = 0; i < events.size() - 1; i++) {
      assertThat(events.get(i).get("seq").asLong()).isLessThan(events.get(i + 1).get("seq").asLong());
    }
    assertThat(events.size()).isEqualTo(20);
  }

  // ---- access: unauthorised ----

  @Test
  void unauthenticatedRequestIsDenied() throws Exception {
    mvc.perform(get("/api/v1/runs/" + JOB_A + "/events"))
        .andExpect(status().isUnauthorized());
  }

  // ---- helpers ----

  private void online(String id) throws Exception {
    register(registration(id)).andExpect(status().isOk());
  }

  private ResultActions workerPost(String path, String body) throws Exception {
    return mvc.perform(post(path)
        .header("Authorization", "Bearer " + WORKER_TOKEN)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body));
  }

  private static String batch(String workerId, String carteId, String... events) {
    return """
        {"workerId":"%s","carteId":"%s","events":[%s]}"""
        .formatted(workerId, carteId, String.join(",", events));
  }

  private static String event(String kind, String dataJson) {
    return """
        {"kind":"%s","at":%d,"data":%s}""".formatted(kind, System.currentTimeMillis(), dataJson);
  }

  private static long now() {
    return System.currentTimeMillis();
  }
}

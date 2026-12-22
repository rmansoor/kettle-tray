package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import io.github.rmansoor.tray.jobs.JobSupervisor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** The rows a preview of the Pentaho Server kept on its worker (CWDI-329): for its submitter and admins only. */
// The same settings as JobLogApiTest, so both share one Spring context (and one database pool on CI).
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.runs.log-timeout=1s",
    "tray.workers.allowed-cidrs=127.0.0.0/8",
    "tray.server-runs.servers.pipelines=https://pentaho.internal:8443/pentaho",
    "logging.level.org.springframework.web=TRACE"})
class PreviewRowsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PIPELINES = "test-pipelines-token-0001";
  private static final String SCHEDULER = "test-scheduler-token-0002";
  private static final String ROWS = """
      {"fields":[{"name":"id","type":"Integer"},{"name":"pw","type":"String"}]}
      [1,"***"]
      [2,"***"]
      {"end":true,"rows":2,"truncated":false,"stoppedBy":null,"error":null}
      """;
  private RunLogStub carte;

  @Autowired JobSupervisor supervisor;

  @BeforeEach
  void workerThatOffersRows() throws Exception {
    carte = new RunLogStub();
    carte.answer = ROWS;
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\",\"rows\"],\"startedAt\":"))
        .andExpect(status().isOk());
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private String submit(String token, boolean preview) throws Exception {
    return submit(token, preview, "");
  }

  private ResultActions send(String token, boolean preview, String extra) throws Exception {
    String body = """
        {"kind":"trans","name":"look","runId":"%s","requestedBy":"suzy","origin":"DESIGNER","needsAllSteps":false,
         "source":{"type":"server","path":"/home/suzy/look.ktr","kettle":"11.1"}%s%s}"""
        .formatted(UUID.randomUUID(), preview ? ",\"preview\":true" : "", extra);
    return mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private String submit(String token, boolean preview, String extra) throws Exception {
    String answer = send(token, preview, extra).andExpect(status().isCreated())
        .andReturn().getResponse().getContentAsString();
    return JSON.readTree(answer).get("jobId").asText();
  }

  private void running(String jobId) {
    jdbc.sql("UPDATE tray_job SET state = 'RUNNING', worker_id = 'w1', carte_id = 'c-1' WHERE job_id = ?")
        .param(jobId).update();
  }

  private ResultActions rows(String jobId, String token) throws Exception {
    return mvc.perform(get("/api/v1/jobs/{id}/rows", jobId).header("Authorization", "Bearer " + token));
  }

  @Test
  void theSubmitterReadsThePreviewsKeptRowsFromItsWorker() throws Exception {
    String id = submit(PIPELINES, true);
    running(id);
    String answer = rows(id, PIPELINES).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    assertThat(answer.lines()).hasSize(4);
    assertThat(answer).contains("[1,\"***\"]").contains("\"rows\":2");
    assertThat(carte.calls).hasSize(1);
    RunLogStub.Call call = carte.calls.get(0);
    assertThat(call.path()).isEqualTo("/kettle/trayRows/");
    assertThat(call.signature()).as("signed like every question to a worker").isNotBlank();
    assertThat(JSON.readTree(call.body()).get("trayJobId").asText()).isEqualTo(id);
    assertThat(JSON.readTree(call.body()).get("kept").asBoolean()).isTrue();
    rows(id, ADMIN_TOKEN).andExpect(status().isOk());
  }

  @Test
  void noOneElseAndNoOtherJobHasRowsHere() throws Exception {
    String preview = submit(PIPELINES, true);
    running(preview);
    rows(preview, SCHEDULER).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("unknown_job"));
    String run = submit(PIPELINES, false);
    running(run);
    rows(run, PIPELINES).andExpect(status().isNotFound());
    rows(run, ADMIN_TOKEN).andExpect(status().isNotFound());
    rows(UUID.randomUUID().toString(), ADMIN_TOKEN).andExpect(status().isNotFound());
    rows(preview, SUBMIT_TOKEN).andExpect(status().isNotFound());
    assertThat(carte.calls).as("nothing refused reached the worker").isEmpty();
  }

  @Test
  void beforeTheRunAndAfterTheRowsAreGoneTheAnswerSaysSo() throws Exception {
    String id = submit(PIPELINES, true);
    rows(id, PIPELINES).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("not_started"));
    running(id);
    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\",\"message\":\"no rows\"}";
    rows(id, PIPELINES).andExpect(status().isGone()).andExpect(jsonPath("$.error").value("no_rows"));
  }

  @Test
  void aPreviewIsKeptShortByTray() throws Exception {
    String fallback = submit(PIPELINES, true);
    assertThat(JSON.readTree(adminBody(fallback)).get("timeoutSeconds").asInt()).as("the cap, when none was asked")
        .isEqualTo(120);
    String shorter = submit(PIPELINES, true, ",\"timeoutSeconds\":10");
    assertThat(JSON.readTree(adminBody(shorter)).get("timeoutSeconds").asInt()).isEqualTo(10);
    send(PIPELINES, true, ",\"timeoutSeconds\":121").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("tray.dispatch.preview-max-seconds")));
    // Other runs keep what they ask for.
    String run = submit(PIPELINES, false, ",\"timeoutSeconds\":3600");
    assertThat(JSON.readTree(adminBody(run)).get("timeoutSeconds").asInt()).isEqualTo(3600);

    // Tray ends a preview at the cap, as any job at its timeout.
    running(fallback);
    jdbc.sql("UPDATE tray_job SET started_at = ? WHERE job_id = ?")
        .param(java.sql.Timestamp.from(clock.instant())).param(fallback).update();
    beat("w1", heartbeat(2, 1)).andExpect(status().isOk());
    supervisor.superviseOnce();
    assertThat(JSON.readTree(adminBody(fallback)).get("state").asText()).as("not yet").isEqualTo("RUNNING");
    clock.advance(java.time.Duration.ofSeconds(120));
    beat("w1", heartbeat(3, 1)).andExpect(status().isOk());
    supervisor.superviseOnce();
    assertThat(JSON.readTree(adminBody(fallback)).get("state").asText()).isEqualTo("FAILED");
    assertThat(JSON.readTree(adminBody(fallback)).get("errorCode").asText())
        .isEqualTo(io.github.rmansoor.tray.jobs.Why.TIMED_OUT);
  }

  private String adminBody(String jobId) throws Exception {
    return mvc.perform(get("/api/v1/jobs/{id}", jobId).header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
  }
}

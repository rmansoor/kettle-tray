package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class JobApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  private ResultActions submit(String token, String body) throws Exception {
    return mvc.perform(post("/api/v1/jobs").header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions submit(String body) throws Exception {
    return submit(SUBMIT_TOKEN, body);
  }

  private ResultActions as(String token, String method, String path, Object... vars) throws Exception {
    var request = method.equals("GET") ? get(path, vars) : post(path, vars);
    return mvc.perform(request.header("Authorization", "Bearer " + token));
  }

  private static String job(String path, int priority) {
    return """
        {"kind":"job","source":{"type":"file","path":"%s"},"priority":%d}""".formatted(path, priority);
  }

  private String submittedId(String body) throws Exception {
    return JSON.readTree(body(submit(body).andExpect(status().isCreated()))).get("jobId").asText();
  }

  @Test
  void aSubmittedJobIsQueuedAndNeverEchoesValues() throws Exception {
    ResultActions r = submit("""
            {"kind":"trans","source":{"type":"file","path":"/etl/load_dw.ktr"},
             "parameters":{"DB_PASSWORD":"s3cret!","RUN_DATE":"2026-12-10"},"variables":{"KETTLE_X":"secret-too"},
             "requiredLabels":{"region":"eu-west"},"priority":7,"timeoutSeconds":3600,"maxAttempts":2}""")
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", containsString("/api/v1/jobs/")))
        .andExpect(jsonPath("$.state").value("QUEUED"))
        .andExpect(jsonPath("$.name").value("load_dw"))
        .andExpect(jsonPath("$.submittedBy").value("submitter"))
        .andExpect(jsonPath("$.submittedAt").value("2026-12-08T10:00:00Z"))
        .andExpect(jsonPath("$.parameterNames", contains("DB_PASSWORD", "RUN_DATE")))
        .andExpect(jsonPath("$.variableNames", contains("KETTLE_X")))
        .andExpect(jsonPath("$.requiredLabels.region").value("eu-west"))
        .andExpect(jsonPath("$.attempts").value(0))
        .andExpect(jsonPath("$.workerId").isEmpty());
    String body = body(r);
    assertThat(body).doesNotContain("s3cret!").doesNotContain("secret-too");
    assertMatchesResponse("/jobs", "post", 201, body);

    String id = JSON.readTree(body).get("jobId").asText();
    String fetched = body(as(SUBMIT_TOKEN, "GET", "/api/v1/jobs/{id}", id).andExpect(status().isOk()));
    assertThat(fetched).doesNotContain("s3cret!");
    assertMatches("Job", fetched);
    assertThat(jdbc.sql("SELECT parameters FROM tray_job WHERE job_id = ?").param(id).query(String.class).single())
        .as("values are kept for dispatch").contains("s3cret!");
  }

  @Test
  void theQueueIsOrderedByPriorityThenSubmission() throws Exception {
    String low = submittedId(job("/etl/a.kjb", 1));
    clock.advance(Duration.ofSeconds(1));
    String high1 = submittedId(job("/etl/b.kjb", 9));
    clock.advance(Duration.ofSeconds(1));
    String normal = submittedId(job("/etl/c.kjb", 5));
    clock.advance(Duration.ofSeconds(1));
    String high2 = submittedId(job("/etl/d.kjb", 9));
    String cancelled = submittedId(job("/etl/e.kjb", 9));
    as(SUBMIT_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", cancelled).andExpect(status().isOk());

    ResultActions r = adminGet("/api/v1/jobs")
        .andExpect(jsonPath("$.jobs[*].jobId", contains(high1, high2, normal, low, cancelled)));
    assertMatchesResponse("/jobs", "get", 200, body(r));
    adminGet("/api/v1/jobs?state=QUEUED&limit=2").andExpect(jsonPath("$.jobs[*].jobId", contains(high1, high2)));
    adminGet("/api/v1/jobs?state=CANCELLED").andExpect(jsonPath("$.jobs[*].jobId", contains(cancelled)));
    adminGet("/api/v1/environment").andExpect(jsonPath("$.queueDepth").value(4));
  }

  @Test
  void aQueuedJobIsCancelledOnce() throws Exception {
    String id = submittedId(job("/etl/a.kjb", 5));
    ResultActions r = as(SUBMIT_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CANCELLED"))
        .andExpect(jsonPath("$.error").value("cancelled by submitter"))
        .andExpect(jsonPath("$.endedAt").value("2026-12-08T10:00:00Z"));
    assertMatchesResponse("/jobs/{jobId}/cancel", "post", 200, body(r));
    // Again, by someone else: fine, and the job stays as it was.
    as(ADMIN_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.error").value("cancelled by submitter"));
  }

  @Test
  void aSubmitterHasOnlyItsOwnJobs() throws Exception {
    String pipelines = "test-pipelines-token-0001";
    String theirs = submittedId(job("/etl/a.kjb", 5)); // the shared submit token's
    String own = JSON.readTree(body(submit(pipelines, job("/etl/b.kjb", 5)).andExpect(status().isCreated()))).get("jobId").asText();
    for (String[] pair : new String[][] {{pipelines, theirs}, {SUBMIT_TOKEN, own}, {"test-scheduler-token-0002", own}}) {
      for (String[] call : new String[][] {{"GET", ""}, {"GET", "/attempts"}, {"POST", "/cancel"}}) {
        as(pair[0], call[0], "/api/v1/jobs/{id}" + call[1], pair[1])
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").value("unknown_job"))
            .andExpect(jsonPath("$.message").value("No job " + pair[1] + "."));
      }
    }
    for (String[] pair : new String[][] {{pipelines, own}, {SUBMIT_TOKEN, theirs}, {ADMIN_TOKEN, own}, {ADMIN_TOKEN, theirs}}) {
      as(pair[0], "GET", "/api/v1/jobs/{id}", pair[1]).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("QUEUED"));
      as(pair[0], "GET", "/api/v1/jobs/{id}/attempts", pair[1]).andExpect(status().isOk());
    }
    as(pipelines, "POST", "/api/v1/jobs/{id}/cancel", own).andExpect(status().isOk());
    as(ADMIN_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", theirs).andExpect(status().isOk());
  }

  @Test
  void unknownAndMalformedJobIdsAre404() throws Exception {
    for (String id : new String[] {"6f1c2d7e-0000-4000-8000-000000000000", "not-a-uuid", "1-1-1-1-1"}) {
      ResultActions r = as(SUBMIT_TOKEN, "GET", "/api/v1/jobs/{id}", id)
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.error").value("unknown_job"));
      assertMatches("Error", body(r));
      as(SUBMIT_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", id).andExpect(status().isNotFound());
    }
  }

  @Test
  void submissionsAreValidated() throws Exception {
    String[] bad = {
        "{\"kind\":\"job\"}",
        "{\"kind\":\"other\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"}}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"ftp\",\"path\":\"/a.kjb\"}}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"\"}}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"repository\",\"path\":\"/public/a\"}}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"},\"priority\":10}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"},\"maxAttempts\":0}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"},\"parameters\":{\"bad name\":\"x\"}}",
        "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"},\"variables\":{\"X\":\"" + "v".repeat(4097) + "\"}}",
        "{not json",
    };
    for (String body : bad) {
      ResultActions r = submit(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_request"));
      assertMatches("Error", body(r));
    }
    adminGet("/api/v1/jobs").andExpect(jsonPath("$.jobs", hasSize(0)));
  }

  @Test
  void aRepositoryJobKeepsItsRepositoryAndAFileDefaultsItsName() throws Exception {
    submit("{\"kind\":\"job\",\"source\":{\"type\":\"repository\",\"path\":\"/public/etl/nightly\",\"repository\":\"prod\"},\"name\":\"Nightly\"}")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.name").value("Nightly"))
        .andExpect(jsonPath("$.source.repository").value("prod"));
    submit(job("C:\\\\etl\\\\Load Sales.KJB", 5))
        .andExpect(jsonPath("$.name").value("Load Sales"))
        .andExpect(jsonPath("$.source.repository").doesNotExist())
        .andExpect(jsonPath("$.priority").value(5));
  }

  @Test
  void thePlacementPreviewPicksTheLeastUsedMatchingWorker() throws Exception {
    register(registration("busy-eu", "busy", "https://busy.internal:8081", "{\"region\":\"eu-west\"}")).andExpect(status().isOk());
    register(registration("idle-eu", "idle", "https://idle.internal:8081", "{\"region\":\"eu-west\"}")).andExpect(status().isOk());
    register(registration("idle-us", "us", "https://us.internal:8081", "{\"region\":\"us-east\"}")).andExpect(status().isOk());
    beat("busy-eu", heartbeat(1, 3)).andExpect(status().isOk());
    beat("idle-eu", heartbeat(1, 1)).andExpect(status().isOk());
    beat("idle-us", heartbeat(1, 0)).andExpect(status().isOk());
    String id = submittedId("""
        {"kind":"job","source":{"type":"file","path":"/etl/a.kjb"},"requiredLabels":{"region":"eu-west"}}""");

    ResultActions r = adminGet("/api/v1/jobs/{id}/placement", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerId").value("idle-eu"))
        .andExpect(jsonPath("$.reason").value("idle-eu: 3 of 4 slots free, load 0.30/core, 63% heap free; best of 2 eligible"))
        .andExpect(jsonPath("$.candidates[*].workerId", contains("idle-eu", "busy-eu", "idle-us")))
        .andExpect(jsonPath("$.candidates[2].excludedBecause").value("lacks label region=eu-west"));
    assertMatchesResponse("/jobs/{jobId}/placement", "get", 200, body(r));

    // Two jobs Tray just dispatched to idle-eu, after its heartbeat, fill it up to 3 of 4 like busy-eu.
    clock.advance(Duration.ofSeconds(5));
    for (int i = 0; i < 2; i++) {
      jdbc.sql("""
              INSERT INTO tray_job (job_id, state, kind, name, source_type, source_path, parameters, variables,
                required_labels, priority, max_attempts, attempts, submitted_at, submitted_by, worker_id, dispatched_at)
              VALUES (?, 'DISPATCHED', 'job', 'x', 'file', '/x.kjb', '{}', '{}', '{}', 5, 1, 1, ?, 'admin', 'idle-eu', ?)""")
          .params(java.util.UUID.randomUUID().toString(), java.time.OffsetDateTime.now(clock), java.time.OffsetDateTime.now(clock))
          .update();
    }
    adminGet("/api/v1/jobs/{id}/placement", id)
        .andExpect(jsonPath("$.workerId").value("busy-eu"))
        .andExpect(jsonPath("$.candidates[?(@.workerId=='idle-eu')].freeSlots", contains(1)));

    // Only a queued job has a placement to preview, and only an admin can ask.
    as(SUBMIT_TOKEN, "GET", "/api/v1/jobs/{id}/placement", id).andExpect(status().isForbidden());
    as(SUBMIT_TOKEN, "POST", "/api/v1/jobs/{id}/cancel", id).andExpect(status().isOk());
    adminGet("/api/v1/jobs/{id}/placement", id).andExpect(status().isConflict());
  }

  @Test
  void withNoMatchingWorkerThePreviewSaysWhy() throws Exception {
    String id = submittedId(job("/etl/a.kjb", 5));
    ResultActions r = adminGet("/api/v1/jobs/{id}/placement", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.workerId").isEmpty())
        .andExpect(jsonPath("$.reason").value("no worker is registered"))
        .andExpect(jsonPath("$.candidates", hasSize(0)));
    assertMatchesResponse("/jobs/{jobId}/placement", "get", 200, body(r));
  }

  @Test
  void whoCanDoWhat() throws Exception {
    String id = submittedId(job("/etl/a.kjb", 5));
    // The submit token submits, reads one job and cancels; it can't list the queue or touch workers.
    as(SUBMIT_TOKEN, "GET", "/api/v1/jobs").andExpect(status().isForbidden());
    as(SUBMIT_TOKEN, "GET", "/api/v1/workers").andExpect(status().isForbidden());
    as(SUBMIT_TOKEN, "GET", "/api/v1/environment").andExpect(status().isForbidden());
    // Workers can't submit or read jobs.
    submit(WORKER_TOKEN, job("/etl/b.kjb", 5)).andExpect(status().isForbidden());
    as(WORKER_TOKEN, "GET", "/api/v1/jobs/{id}", id).andExpect(status().isForbidden());
    // No token, or a wrong one.
    mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(job("/etl/c.kjb", 5)))
        .andExpect(status().isUnauthorized());
    submit("not-a-real-token-at-all", job("/etl/c.kjb", 5)).andExpect(status().isUnauthorized());
    // The admin can do everything, and is recorded as such.
    submit(ADMIN_TOKEN, job("/etl/d.kjb", 5)).andExpect(status().isCreated()).andExpect(jsonPath("$.submittedBy").value("admin"));
    adminGet("/api/v1/jobs").andExpect(jsonPath("$.jobs", hasSize(2))).andExpect(jsonPath("$.jobs[*].submittedBy", not(contains("worker"))));
  }
}

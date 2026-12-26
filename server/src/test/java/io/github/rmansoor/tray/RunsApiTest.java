package io.github.rmansoor.tray;

import static io.github.rmansoor.tray.ContractValidator.assertMatches;
import static io.github.rmansoor.tray.ContractValidator.assertMatchesResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.registry.Reaper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

class RunsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String JOB_ID = "6f1c2d7e-0001-4a1b-8c2d-000000000001";

  @Autowired Reaper reaper;

  private static String beatWithRuns(long seq, int slotsInUse, String runsJson) {
    return """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1073741824,"heapMaxBytes":8589934592,
         "loadAverage":1.0,"threadCount":90,"uptimeMs":60000,"slotsInUse":%d},"runs":[%s]}"""
        .formatted(seq, slotsInUse, runsJson);
  }

  private static String run(String carteId, String kind, String name, String status, String startedAt, String endedAt,
      String extra) {
    return """
        {"carteId":"%s","kind":"%s","name":"%s","status":"%s"%s%s%s}""".formatted(carteId, kind, name, status,
        startedAt == null ? "" : ",\"startedAt\":\"" + startedAt + "\"",
        endedAt == null ? "" : ",\"endedAt\":\"" + endedAt + "\"",
        extra == null ? "" : "," + extra);
  }

  private void online(String id) throws Exception {
    register(registration(id)).andExpect(status().isOk());
  }

  @Test
  void heartbeatRunsAreStoredAndUpdatedInPlace() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(1, 2, String.join(",",
        run("c-1", "trans", "load_dw", "Running", "2026-12-08T09:59:00Z", null, "\"trayJobId\":\"" + JOB_ID + "\""),
        run("c-2", "job", "nightly", "Running", "2026-12-08T09:59:30Z", null, null))))
        .andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.snapshot.runningCount").value(2));

    clock.advance(Duration.ofSeconds(15));
    beat("w1", beatWithRuns(2, 1, run("c-1", "trans", "load_dw", "Finished (with errors)", "2026-12-08T09:59:00Z",
        "2026-12-08T10:00:20Z", "\"error\":\"Table output: duplicate key\""))).andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.snapshot.runningCount").value(1));

    ResultActions r = adminGet("/api/v1/runs")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runs", hasSize(2)))
        .andExpect(jsonPath("$.runs[*].carteId", contains("c-2", "c-1")))
        .andExpect(jsonPath("$.runs[1].state").value("failed"))
        .andExpect(jsonPath("$.runs[1].status").value("Finished (with errors)"))
        .andExpect(jsonPath("$.runs[1].error").value("Table output: duplicate key"))
        .andExpect(jsonPath("$.runs[1].durationMs").value(80_000))
        .andExpect(jsonPath("$.runs[1].trayJobId").value(JOB_ID))
        .andExpect(jsonPath("$.runs[1].workerName").value("name-w1"))
        .andExpect(jsonPath("$.runs[0].state").value("running"))
        .andExpect(jsonPath("$.runs[0].durationMs").isEmpty())
        .andExpect(jsonPath("$.nextCursor").isEmpty());
    assertMatchesResponse("/runs", "get", 200, body(r));
  }

  @Test
  void runsTheOldProcessDidNotEndAreLostWhenTheWorkerRestarts() throws Exception {
    online("w1");
    online("w2");
    beat("w1", beatWithRuns(1, 2, String.join(",",
        run("c-1", "trans", "going", "Running", "2026-12-08T09:59:00Z", null, null),
        run("c-2", "job", "held", "Paused", "2026-12-08T09:58:00Z", null, null),
        run("c-3", "job", "done", "Finished", "2026-12-08T09:57:00Z", "2026-12-08T09:57:10Z", null))))
        .andExpect(status().isOk());
    beat("w2", beatWithRuns(1, 1, run("c-9", "trans", "elsewhere", "Running", "2026-12-08T09:56:00Z", null, null)))
        .andExpect(status().isOk());

    online("w1"); // the same process again, as after a 404
    adminGet("/api/v1/runs?status=lost").andExpect(jsonPath("$.runs", hasSize(0)));

    register(registration("w1").replace("2026-12-08T09:59:50Z", "2026-12-08T10:00:30Z")).andExpect(status().isOk());
    beat("w1", beatWithRuns(1, 1, run("c-4", "trans", "new", "Running", "2026-12-08T10:00:40Z", null, null)))
        .andExpect(status().isOk());
    ResultActions r = adminGet("/api/v1/runs")
        .andExpect(jsonPath("$.runs[*].carteId", contains("c-4", "c-1", "c-2", "c-3", "c-9")))
        .andExpect(jsonPath("$.runs[*].state", contains("running", "lost", "lost", "finished", "running")))
        .andExpect(jsonPath("$.runs[1].status").value("Running"))
        .andExpect(jsonPath("$.runs[1].endedAt").isEmpty())
        .andExpect(jsonPath("$.runs[1].error").value("The worker restarted (its new process started at "
            + "2026-12-08T10:00:30Z) before it reported how this run ended."))
        .andExpect(jsonPath("$.runs[1].errorCode").value("worker_restarted"))
        .andExpect(jsonPath("$.runs[0].errorCode").doesNotExist());
    assertMatchesResponse("/runs", "get", 200, body(r));
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.snapshot.runningCount").value(1));
    adminGet("/api/v1/runs?status=lost").andExpect(jsonPath("$.runs", hasSize(2)));
    ResultActions kept = adminGet("/api/v1/runs/w1/c-1/kept")
        .andExpect(jsonPath("$.state").value("unavailable")).andExpect(jsonPath("$.reason").value("run_gone"));
    assertMatches("KeptLog", body(kept));
  }

  @Test
  void runsOfAWorkerThatStaysAwayAreLostAfterADayUnlessItReportsThem() throws Exception {
    online("w1");
    online("w2");
    String going = run("c-1", "trans", "going", "Running", "2026-12-08T09:59:00Z", null, null);
    beat("w1", beatWithRuns(1, 1, going)).andExpect(status().isOk());
    beat("w2", beatWithRuns(1, 1, run("c-2", "trans", "other", "Running", "2026-12-08T09:58:00Z", null, null)))
        .andExpect(status().isOk());
    clock.advance(Duration.ofSeconds(60));
    reaper.run(); // both offline
    clock.advance(Duration.ofHours(24).minusSeconds(1));
    reaper.run();
    adminGet("/api/v1/runs?status=lost").andExpect(jsonPath("$.runs", hasSize(0)));

    online("w2"); // back, and silent about its run so far
    clock.advance(Duration.ofSeconds(1));
    reaper.run();
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[*].state", contains("lost", "running")))
        .andExpect(jsonPath("$.runs[0].error")
            .value("Tray hasn't heard from the worker for 24h, so how this run ended isn't known."))
        .andExpect(jsonPath("$.runs[0].errorCode").value("worker_gone"));

    online("w1"); // the same process, which was only cut off
    beat("w1", beatWithRuns(1, 1, going)).andExpect(status().isOk());
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[0].state").value("running"))
        .andExpect(jsonPath("$.runs[0].error").isEmpty()).andExpect(jsonPath("$.runs[0].errorCode").doesNotExist());
  }

  @Test
  void runsAreNotLostBecauseTrayItselfWasOffForADay() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(1, 1, run("c-1", "trans", "going", "Running", "2026-12-08T09:59:00Z", null, null)))
        .andExpect(status().isOk());
    clock.advance(Duration.ofDays(2)); // no reaper in between
    reaper.run();
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("OFFLINE"));
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[0].state").value("running"));
  }

  @Test
  void aDuplicateBeatDoesNotRewriteRuns() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(5, 0, run("c-1", "trans", "t", "Finished", "2026-12-08T09:59:00Z", "2026-12-08T09:59:10Z", null)))
        .andExpect(status().isOk());
    // An old beat arriving late still says Running; it must not undo the finish.
    beat("w1", beatWithRuns(4, 1, run("c-1", "trans", "t", "Running", "2026-12-08T09:59:00Z", null, null)))
        .andExpect(status().isOk());
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs[0].state").value("finished"));
  }

  @Test
  void oddRunEntriesAreCleanedUpWithoutFailingTheHeartbeat() throws Exception {
    online("w1");
    String longName = "n".repeat(300);
    beat("w1", beatWithRuns(1, 0, String.join(",",
        run("c-1", "trans", longName, "Waiting", null, null, "\"trayJobId\":\"not-a-uuid\""),
        run("c".repeat(129), "job", "too-long-id", "Running", null, null, null))))
        .andExpect(status().isOk());
    adminGet("/api/v1/runs")
        .andExpect(jsonPath("$.runs", hasSize(1)))
        .andExpect(jsonPath("$.runs[0].name").value("n".repeat(255)))
        .andExpect(jsonPath("$.runs[0].trayJobId").isEmpty())
        .andExpect(jsonPath("$.runs[0].state").value("waiting"))
        .andExpect(jsonPath("$.runs[0].startedAt").isEmpty());
  }

  @Test
  void aPlaceholderStartTimeFromAnOlderPluginIsDropped() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(1, 0, run("c-1", "trans", "t", "Running", "1899-12-31T23:00:00Z", null, null)))
        .andExpect(status().isOk());
    adminGet("/api/v1/runs")
        .andExpect(jsonPath("$.runs[0].startedAt").isEmpty())
        .andExpect(jsonPath("$.runs[0].durationMs").isEmpty());
    adminGet("/api/v1/environment").andExpect(jsonPath("$.runs24h.total").value(1));
  }

  @Test
  void runsPageNewestFirstWithFilters() throws Exception {
    online("w1");
    online("w2");
    List<String> w1 = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      w1.add(run("a-" + i, i % 2 == 0 ? "trans" : "job", "t" + i, i == 3 ? "Stopped" : "Finished",
          "2026-12-08T09:0" + i + ":00Z", "2026-12-08T09:0" + i + ":30Z", null));
    }
    beat("w1", beatWithRuns(1, 0, String.join(",", w1))).andExpect(status().isOk());
    // Two runs on w2 that started at the same moment as w1's a-4: the tie is broken by worker, then carte id.
    beat("w2", beatWithRuns(1, 0, String.join(",",
        run("b-2", "trans", "x", "Finished", "2026-12-08T09:04:00Z", null, null),
        run("b-1", "trans", "y", "Finished", "2026-12-08T09:04:00Z", null, null)))).andExpect(status().isOk());

    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      ResultActions r = cursor == null ? adminGet("/api/v1/runs?limit=3") : adminGet("/api/v1/runs?limit=3&cursor={c}", cursor);
      JsonNode page = JSON.readTree(body(r.andExpect(status().isOk())));
      page.get("runs").forEach(n -> seen.add(n.get("workerId").asText() + "/" + n.get("carteId").asText()));
      cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
      pages++;
    } while (cursor != null && pages < 10);
    assertThat(seen).containsExactly("w1/a-4", "w2/b-1", "w2/b-2", "w1/a-3", "w1/a-2", "w1/a-1", "w1/a-0");
    assertThat(new HashSet<>(seen)).hasSize(7);
    assertThat(pages).isEqualTo(3);

    adminGet("/api/v1/runs?worker=w2").andExpect(jsonPath("$.runs[*].carteId", contains("b-1", "b-2")));
    adminGet("/api/v1/runs?status=stopped").andExpect(jsonPath("$.runs[*].carteId", contains("a-3")));
    adminGet("/api/v1/runs?kind=job&worker=w1").andExpect(jsonPath("$.runs[*].carteId", contains("a-3", "a-1")));
    adminGet("/api/v1/runs?from=2026-12-08T09:02:00Z&to=2026-12-08T09:04:00Z")
        .andExpect(jsonPath("$.runs[*].carteId", contains("a-3", "a-2")));

    for (String bad : new String[] {"/api/v1/runs?status=done", "/api/v1/runs?kind=other", "/api/v1/runs?limit=0",
        "/api/v1/runs?cursor=bm9wZQ", "/api/v1/runs?from=yesterday"}) {
      ResultActions r = adminGet(bad).andExpect(status().isBadRequest());
      assertMatches("Error", body(r));
    }
  }

  @Test
  void environmentCountsTheLastDaysRunsAndTheReaperForgetsOldOnes() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(1, 0, String.join(",",
        run("ok", "trans", "t", "Finished", "2026-12-08T09:00:00Z", "2026-12-08T09:01:00Z", null),
        run("bad", "job", "j", "Stopped (with errors)", "2026-12-08T09:10:00Z", "2026-12-08T09:11:00Z", null),
        run("old", "job", "j", "Finished", "2026-12-06T09:00:00Z", "2026-12-06T09:01:00Z", null))))
        .andExpect(status().isOk());
    adminGet("/api/v1/environment")
        .andExpect(jsonPath("$.runs24h.total").value(2))
        .andExpect(jsonPath("$.runs24h.failed").value(1));

    clock.advance(Duration.ofDays(14).minusMinutes(1));
    reaper.run();
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs", hasSize(3)));
    clock.advance(Duration.ofMinutes(2));
    reaper.run();
    adminGet("/api/v1/runs").andExpect(jsonPath("$.runs", hasSize(0)));
  }

  @Test
  void onlyTheAdminSeesRuns() throws Exception {
    for (String token : Set.of(WORKER_TOKEN, SUBMIT_TOKEN)) {
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/runs")
          .header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
    }
  }

  /** CWDI-458: a worker reported an unsaved pipeline with no name; Tray refused every heartbeat and took it offline. */
  @Test
  void aRunWithoutANameDoesNotCostTheWorkerItsHeartbeat() throws Exception {
    online("w1");
    beat("w1", beatWithRuns(1, 1, String.join(",",
        run("c-1", "trans", "", "Finished (with errors)", "2026-12-08T09:59:00Z", "2026-12-08T10:00:10Z", null),
        run("c-2", "job", "  ", "Running", "2026-12-08T09:59:30Z", null, null))))
        .andExpect(status().isOk());
    adminGet("/api/v1/runs")
        .andExpect(jsonPath("$.runs", hasSize(2)))
        .andExpect(jsonPath("$.runs[?(@.carteId == 'c-1')].name").value("c-1"))
        .andExpect(jsonPath("$.runs[?(@.carteId == 'c-2')].name").value("c-2"));
    clock.advance(Duration.ofSeconds(15));
    beat("w1", beatWithRuns(2, 1, run("c-2", "job", "", "Running", "2026-12-08T09:59:30Z", null, null)))
        .andExpect(status().isOk());
    adminGet("/api/v1/workers/{id}", "w1").andExpect(jsonPath("$.state").value("ONLINE"));
  }
}

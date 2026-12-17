package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.LogFetcher;
import io.github.rmansoor.tray.runs.KeptLogs;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Logs of ended runs, kept in Tray (CWDI-250). The worker is a stub; the database is the real one of the build. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.runs.logs.max-size=100KB",
    "tray.runs.logs.total-size=100KB",
    "logging.level.org.springframework.web=TRACE",
    "logging.level.org.springframework.jdbc=TRACE",
    "logging.level.org.apache.hc=DEBUG"})
@ExtendWith(OutputCaptureExtension.class)
class KeptLogsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String KEPT = "/api/v1/runs/{w}/{c}/kept";
  private static final String MARKER = "password=hunter2-in-the-log";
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
  @Autowired KeptLogs kept;

  private RunLogStub carte;
  /** Carte id -> the log the worker has, line by line. */
  private final Map<String, List<String>> logs = new HashMap<>();
  private long seq;

  @BeforeEach
  void worker() throws Exception {
    carte = new RunLogStub();
    carte.answers = this::answer;
    register(registration("w1", "w1", carte.url(), "{}").replace("\"startedAt\":",
        "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"run-details\"],\"startedAt\":")).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  /** As the worker's plugin does: from 0 the end of the log, from a line on as much as fits. */
  private String answer(RunLogStub.Call call) {
    try {
      JsonNode ask = JSON.readTree(call.body());
      if (call.path().contains("trayDetails")) {
        String entry = ask.path("path").path(0).path("name").asText("");
        return Files.readString(Path.of("../api/fixtures/run-details-" + (entry.isEmpty() ? "job" : "trans") + ".json"));
      }
      List<String> lines = logs.getOrDefault(ask.path("carteId").asText(), List.of(MARKER));
      int from = ask.path("fromLine").asInt();
      int max = 20_000;
      int first;
      int end;
      if (from == 0) {
        end = lines.size();
        first = end;
        for (int size = 0; first > 0 && (size += lines.get(first - 1).length() + 1) <= max; ) {
          first--;
        }
      } else {
        first = from - 1;
        end = first;
        for (int size = 0; end < lines.size() && (size += lines.get(end).length() + 1) <= max; ) {
          end++;
        }
      }
      StringBuilder text = new StringBuilder();
      lines.subList(first, end).forEach(l -> text.append(l).append('\n'));
      return JSON.writeValueAsString(Map.of("text", text.toString(), "nextLine", end + 1,
          "truncated", from == 0 && first > 0, "more", from > 0 && end < lines.size(), "running", false));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void report(String carteId, String status, Instant ended) throws Exception {
    beat("w1", """
        {"seq":%d,"at":"2026-12-08T10:00:15Z","metrics":{"heapUsedBytes":1,"heapMaxBytes":2,"threadCount":1,"uptimeMs":1,
         "slotsInUse":0},"runs":[{"carteId":"%s","kind":"job","name":"load_dw","status":"%s",
         "startedAt":"2026-12-08T09:00:00Z"%s}]}""".formatted(++seq, carteId, status,
        ended == null ? "" : ",\"endedAt\":\"" + ended + "\"")).andExpect(status().isOk());
  }

  private ResultActions kept(String more, String carteId) throws Exception {
    return adminGet(KEPT + more, "w1", carteId).andExpect(header().string("Cache-Control", containsString("no-store")));
  }

  private String state(String carteId) throws Exception {
    ResultActions r = kept("", carteId).andExpect(status().isOk());
    ContractValidator.assertMatchesResponse("/runs/{workerId}/{carteId}/kept", "get", 200, body(r));
    return JSON.readTree(body(r)).path("state").asText();
  }

  private String text(String carteId) throws Exception {
    StringBuilder all = new StringBuilder();
    JsonNode page;
    int from = 0;
    do {
      ResultActions r = kept("/log?from=" + from, carteId).andExpect(status().isOk());
      ContractValidator.assertMatches("RunLog", body(r));
      page = JSON.readTree(body(r));
      all.append(page.path("text").asText());
      from = page.path("nextLine").asInt();
    } while (page.path("more").asBoolean());
    return all.toString();
  }

  private void dontServe(String carteId) throws Exception {
    for (String what : List.of("/log", "/details")) {
      ResultActions r = kept(what, carteId).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("not_kept"));
      assertThat(body(r)).doesNotContain("hunter2");
    }
  }

  private long bytes() {
    return jdbc.sql("SELECT COUNT(*) FROM tray_run_log WHERE log_data IS NOT NULL OR details_data IS NOT NULL")
        .query(Long.class).single();
  }

  @Test
  void theLogOfAnEndedRunStaysWhenTheWorkerIsGone(CapturedOutput out) throws Exception {
    report("c1", "Running", null);
    assertThat(fetcher.fetchNext()).as("nothing to fetch while it runs").isFalse();
    assertThat(state("c1")).isEqualTo("none");
    report("c1", "Finished", T0.minusSeconds(5));
    assertThat(state("c1")).isEqualTo("wanted");
    dontServe("c1");
    assertThat(fetcher.fetchNext()).isTrue();
    carte.close();

    assertThat(state("c1")).isEqualTo("kept");
    kept("", "c1").andExpect(jsonPath("$.details").value(true)).andExpect(jsonPath("$.shortened").value(false))
        .andExpect(jsonPath("$.expiresAt").value("2026-12-22T09:59:55Z"));
    assertThat(text("c1")).isEqualTo(MARKER + "\n");
    ResultActions d = kept("/details", "c1").andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("job"));
    ContractValidator.assertMatches("RunDetails", body(d));
    assertThat(JSON.readTree(body(d))).isEqualTo(JSON.readTree(Files.readString(Path.of("../api/fixtures/run-details-job.json"))));
    String entry = null;
    for (JsonNode e : JSON.readTree(body(d)).path("entries")) {
      entry = e.path("opens").asBoolean() ? e.path("copy").asInt() + ":" + e.path("name").asText() : entry;
    }
    mvc.perform(get(KEPT + "/details", "w1", "c1").param("path", entry).header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("trans"));
    mvc.perform(get(KEPT + "/details", "w1", "c1").param("path", "0:nobody").header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("no_such_sub_run"));

    assertThat(out).contains("kept run log read worker=w1 run=c1 from=0 actor=admin")
        .contains("kept run details read worker=w1 run=c1 actor=admin")
        .doesNotContain("hunter2").doesNotContain(KEY).doesNotContain(KEY.substring(0, 8));
    for (byte[] b : jdbc.sql("SELECT log_data FROM tray_run_log").query((rs, i) -> rs.getBytes(1)).list()) {
      assertThat(new String(b, StandardCharsets.ISO_8859_1)).doesNotContain("hunter2");
    }
  }

  @Test
  void reportingTheSameEndAgainFetchesNothingButANewRunUnderTheSameIdDoes() throws Exception {
    report("c1", "Finished", T0.minusSeconds(5));
    report("c1", "Finished", T0.minusSeconds(5));
    assertThat(fetcher.fetchNext()).isTrue();
    report("c1", "Finished", T0.minusSeconds(5)); // a worker that registers again resends what it knows
    assertThat(fetcher.fetchNext()).isFalse();
    assertThat(state("c1")).isEqualTo("kept");

    logs.put("c1", List.of("the second time"));
    report("c1", "Running", null);
    dontServe("c1");
    report("c1", "Finished", T0.minusSeconds(1));
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(text("c1")).isEqualTo("the second time\n");
    logs.put("c1", List.of("the third time"));
    report("c1", "Finished", T0); // it ran between two heartbeats
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(text("c1")).isEqualTo("the third time\n");
  }

  @Test
  void aLongLogIsFetchedInPartsAndKeepsItsStartAndItsEnd() throws Exception {
    List<String> whole = new ArrayList<>();
    for (int i = 0; i < 1500; i++) {
      whole.add("line " + i + " " + MARKER);
    }
    logs.put("c1", whole);
    report("c1", "Finished", T0);
    fetcher.fetchNext();
    assertThat(text("c1")).as("within the limit").isEqualTo(String.join("\n", whole) + "\n");

    for (int i = 1500; i < 9000; i++) {
      whole.add("line " + i + " " + MARKER);
    }
    logs.put("c2", whole);
    report("c2", "Finished", T0);
    fetcher.fetchNext();
    kept("", "c2").andExpect(jsonPath("$.shortened").value(true));
    assertThat(text("c2")).startsWith("line 0 ").endsWith("line 8999 " + MARKER + "\n").contains("[Tray: the log was too long");
    assertThat(text("c2").length()).isBetween(101_000, 103_000);
  }

  @Test
  void aWorkerThatDoesntAnswerIsAskedLessAndLessOftenForADay() throws Exception {
    report("c1", "Finished", T0);
    carte.status = 500;
    List<Long> waits = new ArrayList<>();
    Instant last = clock.instant();
    while (state("c1").equals("wanted")) {
      if (fetcher.fetchNext()) {
        waits.add(Duration.between(last, clock.instant()).toSeconds());
        last = clock.instant();
      }
      clock.advance(Duration.ofSeconds(15));
    }
    assertThat(waits).startsWith(0L, 15L, 30L, 60L, 120L).isSorted();
    assertThat(waits.getLast()).isEqualTo(3600L);
    assertThat(waits.size()).isBetween(28, 36);
    assertThat(Duration.between(T0, last)).isBetween(Duration.ofHours(24), Duration.ofHours(25));
    kept("", "c1").andExpect(jsonPath("$.state").value("unavailable")).andExpect(jsonPath("$.reason").value("run_log_unavailable"));
    dontServe("c1");
  }

  @Test
  void aWorkerThatWasAwayIsAskedAgainWhenItIsBack() throws Exception {
    report("c1", "Finished", T0);
    carte.close(); // nothing listens there any more
    for (int i = 0; i < 4; i++) {
      assertThat(fetcher.fetchNext()).isTrue();
      kept("", "c1").andExpect(jsonPath("$.state").value("wanted")).andExpect(jsonPath("$.reason").value("worker_unreachable"));
      clock.advance(Duration.ofHours(1));
    }
    worker();
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(text("c1")).isEqualTo(MARKER + "\n");
  }

  @Test
  void aFetchThatDiedWithTrayIsDoneAgain() throws Exception {
    report("c1", "Finished", T0);
    assertThat(kept.claimNext()).as("claimed, and then Tray stops").isPresent();
    assertThat(fetcher.fetchNext()).isFalse();
    clock.advance(Duration.ofMinutes(16));
    assertThat(fetcher.fetchNext()).isTrue();
    assertThat(state("c1")).isEqualTo("kept");
  }

  @Test
  void aRunTheWorkerNoLongerHasIsNotAskedForAgain() throws Exception {
    report("c1", "Finished", T0);
    carte.status = 404;
    carte.answers = c -> "{\"error\":\"not_found\",\"message\":\"no such job on this worker\"}";
    assertThat(fetcher.fetchNext()).isTrue();
    kept("", "c1").andExpect(jsonPath("$.state").value("unavailable")).andExpect(jsonPath("$.reason").value("run_gone"));
    clock.advance(Duration.ofDays(1));
    assertThat(fetcher.fetchNext()).isFalse();
  }

  @Test
  void anExpiredLogIsRefusedBeforeTheCleanUpAndThenReallyDeleted() throws Exception {
    report("c1", "Finished", T0);
    fetcher.fetchNext();
    clock.advance(Duration.ofDays(14).minusSeconds(1));
    assertThat(text("c1")).contains(MARKER);
    clock.advance(Duration.ofSeconds(1));
    assertThat(state("c1")).isEqualTo("expired");
    dontServe("c1");
    assertThat(bytes()).isEqualTo(1);

    kept.cleanUp(); // what Tray does when it starts, and every hour
    assertThat(bytes()).isZero();
    assertThat(state("c1")).isEqualTo("expired");
    report("c1", "Finished", T0);
    assertThat(fetcher.fetchNext()).as("a worker that reports it again doesn't bring it back").isFalse();

    jdbc.sql("DELETE FROM tray_run").update();
    assertThat(jdbc.sql("SELECT COUNT(*) FROM tray_run_log").query(Long.class).single()).isZero();
    report("c1", "Finished", T0);
    assertThat(fetcher.fetchNext()).isFalse();
    assertThat(state("c1")).isEqualTo("expired");
  }

  @Test
  void theOldestLogsMakeRoomAndThePageIsTold() throws Exception {
    java.util.Random random = new java.util.Random(1);
    for (int n = 1; n <= 3; n++) {
      List<String> lines = new ArrayList<>();
      for (int i = 0; i < 800; i++) {
        lines.add(Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong())
            + Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong()));
      }
      logs.put("c" + n, lines);
      report("c" + n, "Finished", T0.minusSeconds(100 - n));
      fetcher.fetchNext();
    }
    assertThat(List.of(state("c1"), state("c2"), state("c3"))).containsExactly("dropped", "kept", "kept");
    dontServe("c1");
    assertThat(bytes()).isEqualTo(2);
  }

  @Test
  void onlyTheAdminMayReadAndNobodyWithoutAnAuditLine() throws Exception {
    report("c1", "Finished", T0);
    fetcher.fetchNext();
    for (String path : List.of(KEPT, KEPT + "/log", KEPT + "/details")) {
      for (String token : List.of(SUBMIT_TOKEN, WORKER_TOKEN, "test-pipelines-token-0001")) {
        mvc.perform(get(path, "w1", "c1").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
      }
      mvc.perform(get(path, "w1", "c1")).andExpect(status().isUnauthorized());
    }
    var audit = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("io.github.rmansoor.tray.audit");
    audit.setLevel(ch.qos.logback.classic.Level.WARN);
    try {
      for (String what : List.of("/log", "/details")) {
        ResultActions r = kept(what, "c1").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("audit_off"));
        assertThat(body(r)).doesNotContain("hunter2");
      }
    } finally {
      audit.setLevel(null);
    }
    assertThat(text("c1")).contains(MARKER);
    kept("/log?from=-1", "c1").andExpect(status().isBadRequest());
    adminGet(KEPT, "w1", "nope").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("unknown_run"));
  }

  @Test
  void aLogFromAKeyThatIsntSetAnyMoreSaysSo() throws Exception {
    report("c1", "Finished", T0);
    fetcher.fetchNext();
    jdbc.sql("UPDATE tray_run_log SET key_id = 'deadbeef'").update();
    kept("", "c1").andExpect(jsonPath("$.state").value("locked")).andExpect(jsonPath("$.reason").value("key deadbeef"));
    kept("/log", "c1").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("kept_log_locked"));
  }
}

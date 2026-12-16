package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/**
 * GET /api/v1/runs/{workerId}/{carteId}/details (CWDI-247). How the worker is called is shared with the log, so
 * {@link RunLogApiTest} has the rest of that.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.runs.log-timeout=1s",
    "tray.carte.username=cluster",
    "tray.carte.password=cluster-pass",
    "logging.level.org.springframework.web=TRACE"})
@ExtendWith(OutputCaptureExtension.class)
class RunDetailsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String DETAILS = "/api/v1/runs/{w}/{c}/details";
  private static final String ALL = "[\"signed-dispatch\",\"run-log\",\"run-details\"]";

  private RunLogStub carte;

  @BeforeEach
  void workerWithARun() throws Exception {
    carte = new RunLogStub();
    carte.answer = fixture("run-details-job");
    registerWorker(ALL);
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk()); // reports job b2c1
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private static String fixture(String name) throws Exception {
    return Files.readString(Path.of("../api/fixtures/" + name + ".json"));
  }

  private void registerWorker(String capabilities) throws Exception {
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":" + capabilities + ",\"startedAt\":")).andExpect(status().isOk());
  }

  private ResultActions details() throws Exception {
    return adminGet(DETAILS, "w1", "b2c1").andExpect(header().string("Cache-Control", containsString("no-store")));
  }

  private void assertConflict(String code) throws Exception {
    ResultActions r = details().andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(code));
    ContractValidator.assertMatches("Error", body(r));
    assertThat(body(r)).doesNotContain("canary");
  }

  @Test
  void returnsWhatTheWorkerAnswersThroughASignedCall() throws Exception {
    for (String name : List.of("run-details-job", "run-details-trans")) {
      carte.answer = fixture(name);
      ResultActions r = details().andExpect(status().isOk());
      ContractValidator.assertMatchesResponse("/runs/{workerId}/{carteId}/details", "get", 200, body(r));
      assertThat(JSON.readTree(body(r))).isEqualTo(JSON.readTree(carte.answer));
    }
    RunLogStub.Call call = carte.calls.get(0);
    assertThat(call.path()).isEqualTo("/kettle/trayDetails/");
    assertThat(call.signature()).startsWith("v1 t=");
    assertThat(call.authorization()).as("the shared Carte login").isNull();
    assertThat(JSON.readTree(call.body())).isEqualTo(JSON.readTree("{\"kind\":\"job\",\"carteId\":\"b2c1\"}"));
  }

  @Test
  void aPathKeepsCommasColonsAndItsOrder() throws Exception {
    mvc.perform(get(DETAILS, "w1", "b2c1").param("path", "0:Load, then 1:check", "3:Größe/x")
        .param("layoutId", "abc_-1").header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isOk());
    mvc.perform(get(DETAILS, "w1", "b2c1").param("path", "0:a,1:b")
        .header("Authorization", "Bearer " + ADMIN_TOKEN)).andExpect(status().isOk());
    assertThat(JSON.readTree(carte.calls.get(0).body())).isEqualTo(JSON.readTree("{\"kind\":\"job\","
        + "\"carteId\":\"b2c1\",\"layoutId\":\"abc_-1\",\"path\":[{\"name\":\"Load, then 1:check\",\"copy\":0},"
        + "{\"name\":\"Größe/x\",\"copy\":3}]}"));
    assertThat(JSON.readTree(carte.calls.get(1).body()).path("path"))
        .as("one entry with a comma in its name, not two")
        .isEqualTo(JSON.readTree("[{\"name\":\"a,1:b\",\"copy\":0}]"));
  }

  @Test
  void aBadPathOrLayoutIdIs400() throws Exception {
    for (String bad : List.of("?path=Load", "?path=-1:Load", "?path=0:", "?path=1234567:x", "?path=0:" + "x".repeat(201),
        "?" + "path=0:a&".repeat(21), "?layoutId=", "?layoutId=a.b")) {
      adminGet(DETAILS + bad, "w1", "b2c1").andExpect(status().isBadRequest());
    }
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void anythingOutsideTheContractIsDropped() throws Exception {
    ObjectNode more = (ObjectNode) JSON.readTree(fixture("run-details-trans"));
    more.put("sql", "canary");
    ((ObjectNode) more.at("/steps/0")).put("password", "canary");
    ((ObjectNode) more.at("/layout/nodes/0")).put("settings", "canary");
    ((ObjectNode) more.at("/layout")).put("filename", "canary");
    carte.answer = more.toString();
    assertThat(body(details().andExpect(status().isOk()))).doesNotContain("canary");
  }

  @Test
  void anAnswerThatIsNotRunDetailsIsRefused() throws Exception {
    String good = fixture("run-details-trans");
    for (String bad : List.of("[]", "{}", "{\"kind\":\"canary", good.replace("\"trans\"", "\"canary\""),
        good.replaceFirst("\"running\"", "\"canary\""), good.replace("48210", "-1"), good.replace("48210", "\"canary\""),
        good.replace("2026-12-08T10:03:41Z", "canary"), good.replace("\"steps\"", "\"canary\""),
        good.replaceFirst("\"Read orders\"", "\"" + "x".repeat(2001) + "\""), good + " ".repeat(4 * 1024 * 1024))) {
      carte.answer = bad;
      assertConflict("run_details_unavailable");
    }
  }

  @Test
  void onlyTheAdminMayReadThem() throws Exception {
    for (String token : List.of(SUBMIT_TOKEN, WORKER_TOKEN)) {
      mvc.perform(get(DETAILS, "w1", "b2c1").header("Authorization", "Bearer " + token))
          .andExpect(status().isForbidden());
    }
    mvc.perform(get(DETAILS, "w1", "b2c1")).andExpect(status().isUnauthorized());
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void theAuditHasOneLineForARunThatIsPolled(CapturedOutput out) throws Exception {
    // A worker of its own: the other tests' reads of w1 count too.
    register(registration("w7", "w7", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":" + ALL + ",\"startedAt\":")).andExpect(status().isOk());
    beat("w7", heartbeat(1, 1)).andExpect(status().isOk());
    String line = "run details read worker=w7 run=b2c1 actor=admin";
    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\"}";
    adminGet(DETAILS, "w7", "b2c1").andExpect(status().isNotFound());
    assertThat(out).as("nothing was read").doesNotContain(line);
    carte.status = 200;
    carte.answer = fixture("run-details-job");
    // What the caller sends doesn't matter, neither to get a line nor to avoid one.
    for (String query : List.of("", "", "?layoutId=kq3VtE0m9bN2xYwA", "?path=0:a")) {
      adminGet(DETAILS + query, "w7", "b2c1").andExpect(status().isOk());
    }
    assertThat(out.getOut().split(line, -1)).hasSize(2);
    assertThat(out).as("names and notes stay out of the log").doesNotContain("stg_orders").doesNotContain("Every night");
  }

  @Test
  void whatIsGoneIs404() throws Exception {
    adminGet(DETAILS, "w1", "nope").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("unknown_run"));
    carte.status = 404;
    carte.answer = "{\"error\":\"not_found\"}";
    details().andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("run_gone"));
    carte.answer = "{\"error\":\"no_such_sub_run\"}";
    details().andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("no_such_sub_run"));
  }

  @Test
  void aWorkerWithoutTheCapabilityIsNotCalledButKeepsItsLog() throws Exception {
    registerWorker("[\"signed-dispatch\",\"run-log\"]");
    assertConflict("run_details_unsupported");
    assertThat(carte.calls).isEmpty();
    carte.answer = "{\"text\":\"\",\"nextLine\":0,\"truncated\":false,\"more\":false,\"running\":true}";
    adminGet("/api/v1/runs/{w}/{c}/log", "w1", "b2c1").andExpect(status().isOk());
    registerWorker("[\"run-details\"]");
    assertConflict("run_details_unsupported");
  }
}
